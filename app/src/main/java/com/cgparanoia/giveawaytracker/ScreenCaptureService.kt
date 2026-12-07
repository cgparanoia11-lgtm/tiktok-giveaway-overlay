package com.cgparanoia.giveawaytracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var handler: Handler? = null
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private var processing = false
    private var lastScanAt = 0L
    private var lastSentSeconds = -1
    private var lastSentName = ""
    // Confirm names quickly while grouping partial OCR variations.
    private var stableName = ""
    private var pendingNameKey = ""
    private var pendingNameCandidate = ""
    private var pendingNameCount = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java) else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null || resultCode == 0) { stopSelf(); return START_NOT_STICKY }
        createNotificationChannel()
        val notification = Notification.Builder(this, CHANNEL_ID).setContentTitle("Giveaway auto-detection is on")
            .setContentText("Looking for the TikTok giveaway countdown").setSmallIcon(android.R.drawable.ic_menu_view).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIFICATION_ID, notification)
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            beginCapture()
        } catch (_: Exception) { stopSelf() }
        return START_NOT_STICKY
    }

    private fun beginCapture() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION") (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width=metrics.widthPixels; val height=metrics.heightPixels; val density=metrics.densityDpi
        worker=HandlerThread("giveaway-screen-reader").also{it.start()}; handler=Handler(worker!!.looper)
        imageReader=ImageReader.newInstance(width,height,PixelFormat.RGBA_8888,2)
        imageReader?.setOnImageAvailableListener({reader->
            val now=SystemClock.elapsedRealtime()
            if(processing||now-lastScanAt<900L){reader.acquireLatestImage()?.close();return@setOnImageAvailableListener}
            val image=reader.acquireLatestImage()?:return@setOnImageAvailableListener
            processing=true;lastScanAt=now
            val bitmap=imageToBitmap(image);image.close()
            if(bitmap==null){processing=false;return@setOnImageAvailableListener}
            recognizer.process(InputImage.fromBitmap(bitmap,0))
                .addOnSuccessListener { result ->
                    val seconds=findGiveawayTime(result,width,height)
                    val candidate=findStreamerName(result,width,height)
                    val name=stabilizeStreamerName(candidate)
                    if(seconds!=null&&(seconds!=lastSentSeconds||name.isNotBlank()&&name!=lastSentName)){
                        lastSentSeconds=seconds
                        if(name.isNotBlank())lastSentName=name
                        sendBroadcast(Intent(ACTION_TIMER_DETECTED).setPackage(packageName)
                            .putExtra(EXTRA_SECONDS,seconds).putExtra(EXTRA_STREAMER,name))
                    }
                }.addOnCompleteListener{bitmap.recycle();processing=false}
        },handler)
        projection?.registerCallback(object:MediaProjection.Callback(){override fun onStop(){stopSelf()}},handler)
        virtualDisplay=projection?.createVirtualDisplay("GiveawayTimerCapture",width,height,density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,imageReader?.surface,null,handler)
    }

    private fun imageToBitmap(image:Image):Bitmap?=try{
        val plane=image.planes[0];val buffer=plane.buffer;val stride=plane.pixelStride;val row=plane.rowStride
        val paddedWidth=row/stride;val padded=Bitmap.createBitmap(paddedWidth,image.height,Bitmap.Config.ARGB_8888)
        buffer.rewind();padded.copyPixelsFromBuffer(buffer)
        val cropped=Bitmap.createBitmap(padded,0,0,image.width,image.height);padded.recycle();cropped
    }catch(_:Exception){null}

    private fun stabilizeStreamerName(candidate:String):String {
        if(candidate.isBlank()) return stableName
        fun key(value:String)=value.lowercase().filter { it.isLetterOrDigit() }
        val candidateKey=key(candidate).take(5)
        val currentKey=key(stableName).take(5)

        if(stableName.isNotBlank() && candidateKey==currentKey) {
            if(candidate.length>stableName.length) stableName=candidate
            pendingNameKey=""
            pendingNameCandidate=""
            pendingNameCount=0
            return stableName
        }

        if(candidateKey==pendingNameKey) {
            pendingNameCount++
            if(candidate.length>pendingNameCandidate.length) pendingNameCandidate=candidate
        } else {
            pendingNameKey=candidateKey
            pendingNameCandidate=candidate
            pendingNameCount=1
        }

        // Two matching reads are enough to accept a name or recognize a channel change.
        if(pendingNameCount>=2) {
            stableName=pendingNameCandidate
            pendingNameKey=""
            pendingNameCandidate=""
            pendingNameCount=0
        }
        return stableName
    }

    private fun findGiveawayTime(result:com.google.mlkit.vision.text.Text,width:Int,height:Int):Int?{
        // TikTok can place the giveaway countdown directly below the floating
        // gift/Galaxy bar. Keep the scan focused on the upper-left half, but
        // allow more room for devices and layouts where that row sits lower.
        val pattern=Regex("""(?<!\d)([0-5]?\d)\s*[:：]\s*([0-5]\d)(?!\d)""")
        val candidates=result.textBlocks.flatMap{block->block.lines.mapNotNull{line->
            val bounds=line.boundingBox?:return@mapNotNull null
            if(bounds.left>width*0.80f||bounds.top>height*0.60f)return@mapNotNull null
            val match=pattern.find(line.text)?:return@mapNotNull null
            val min=match.groupValues[1].toIntOrNull()?:return@mapNotNull null
            val sec=match.groupValues[2].toIntOrNull()?:return@mapNotNull null
            val total=min*60+sec
            if(total in 1..3600) Triple(bounds.top,bounds.left,total) else null
        }}
        // Prefer the highest, leftmost matching countdown instead of relying
        // on ML Kit's text-block ordering.
        return candidates.minWithOrNull(compareBy<Triple<Int,Int,Int>> { it.first }.thenBy { it.second })?.third
    }

    private fun findStreamerName(result:com.google.mlkit.vision.text.Text,width:Int,height:Int):String {
        val excluded=setOf(
            "LIVE","FOLLOWING","FOR YOU","TIKTOK","SHARE","GIFT","SHOP",
            "COMMENTS","SUBSCRIBE","FOLLOW","VIEWER","VIEWERS","TOP","RANK",
            "RANKING","LEADERBOARD","LIKES","LIKE","SALES","SOLD","SALE",
            "WATCHING","WATCH","JOIN","JOIN NOW","JOIN LIVE","SEND","BATTLE",
            "POPULAR","TRENDING","GUEST","INVITE","MORE"
        )
        val controlWords=Regex("""\\b(JOIN(?:\\s+NOW)?|FOLLOW|FOLLOWING|SUBSCRIBE|LIVE|SEND)\\b.*$""",RegexOption.IGNORE_CASE)
        // Compare text height within the header: the account name is normally
        // one of the most prominent text lines, unlike viewer/like/sales labels.
        val headerLines=result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val b=line.boundingBox ?: return@mapNotNull null
            if(b.top>height*0.19f || b.left>width*0.68f || b.width()>width*0.68f) return@mapNotNull null
            line to b
        }
        val prominentHeight=headerLines.maxOfOrNull { it.second.height() } ?: return ""
        val candidates=headerLines.mapNotNull { (line,b) ->
            if(b.top>height*0.19f || b.left>width*0.62f) return@mapNotNull null
            // Ignore small secondary text and unusually wide UI labels.
            if(b.height()<maxOf(height*0.010f,prominentHeight*0.72f)) return@mapNotNull null
            if(b.height()>height*0.085f || b.width()>width*0.48f) return@mapNotNull null

            val raw=line.text.trim().replace(Regex("""\\s+""")," ")
            val value=raw.replace(controlWords,"").trim().trimEnd('·','|','-','—',':')
            val compact=value.filter { it.isLetterOrDigit() }
            if(value.length !in 5..24 || compact.length<5) return@mapNotNull null
            if(value.contains(Regex("""\\d{1,2}[:：]\\d{2}""")) || value.uppercase() in excluded) return@mapNotNull null
            val letters=value.count { it.isLetter() }
            if(letters<5 || letters.toFloat()/compact.length<0.72f) return@mapNotNull null
            if(value.split(" ").any { it.uppercase() in excluded }) return@mapNotNull null
            // Numbers, currency and ranking-style strings are not account names.
            if(value.any { it.isDigit() } || value.contains('

    private fun createNotificationChannel(){if(Build.VERSION.SDK_INT>=26){
        val manager=getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,"Giveaway auto-detection",NotificationManager.IMPORTANCE_LOW))
    }}
    override fun onDestroy(){virtualDisplay?.release();imageReader?.close();projection?.stop();worker?.quitSafely();try{recognizer.close()}catch(_:Exception){};super.onDestroy()}
    override fun onBind(intent:Intent?):IBinder?=null
    companion object{
        const val ACTION_TIMER_DETECTED="com.cgparanoia.giveawaytracker.TIMER_DETECTED"
        const val ACTION_STOP="com.cgparanoia.giveawaytracker.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE="capture_result_code"
        const val EXTRA_DATA="capture_data"
        const val EXTRA_SECONDS="timer_seconds"
        const val EXTRA_STREAMER="streamer_name"
        private const val CHANNEL_ID="giveaway_capture"
        private const val NOTIFICATION_ID=2
    }
}
) || value.contains('%')) return@mapNotNull null
            val score=(b.height().toFloat()/prominentHeight)*100f - (b.top.toFloat()/height)*18f - (b.left.toFloat()/width)*8f
            Triple(score,b.left,value)
        }
        return candidates.maxWithOrNull(compareBy<Triple<Float,Int,String>> { it.first }.thenBy { -it.second })?.third.orEmpty()
    }

    private fun createNotificationChannel(){if(Build.VERSION.SDK_INT>=26){
        val manager=getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,"Giveaway auto-detection",NotificationManager.IMPORTANCE_LOW))
    }}
    override fun onDestroy(){virtualDisplay?.release();imageReader?.close();projection?.stop();worker?.quitSafely();try{recognizer.close()}catch(_:Exception){};super.onDestroy()}
    override fun onBind(intent:Intent?):IBinder?=null
    companion object{
        const val ACTION_TIMER_DETECTED="com.cgparanoia.giveawaytracker.TIMER_DETECTED"
        const val ACTION_STOP="com.cgparanoia.giveawaytracker.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE="capture_result_code"
        const val EXTRA_DATA="capture_data"
        const val EXTRA_SECONDS="timer_seconds"
        const val EXTRA_STREAMER="streamer_name"
        private const val CHANNEL_ID="giveaway_capture"
        private const val NOTIFICATION_ID=2
    }
}
