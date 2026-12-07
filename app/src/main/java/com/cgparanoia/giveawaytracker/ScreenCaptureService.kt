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
    // Keep the last clear countdown reading so brief visual overlays do not interrupt tracking.
    private var lastClearTimerSeconds = -1
    private var lastClearTimerAt = 0L
    // Smooth out partial or inconsistent OCR readings of the streamer name.
    private val recentNames = ArrayDeque<String>()
    private var stableName = ""
    private var pendingNameKey = ""
    private var pendingNameCount = 0
    // Hold a newly detected streamer until its own countdown is readable.
    private var pendingEntryName = ""
    private var pendingEntrySince = 0L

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
                    val now=SystemClock.elapsedRealtime()
                    val detectedSeconds=findGiveawayTime(result,width,height)
                    if(detectedSeconds!=null){
                        lastClearTimerSeconds=detectedSeconds
                        lastClearTimerAt=now
                    }
                    val candidate=findStreamerName(result,width,height)
                    val name=stabilizeStreamerName(candidate)
                    val isNewEntry=name.isNotBlank() && name!=lastSentName

                    // A previous stream's countdown must never seed a new stream.
                    // Keep the stable name pending and wait for OCR to read this
                    // stream's actual timer (for example, after the Galaxy banner moves).
                    if(isNewEntry && detectedSeconds==null) {
                        if(pendingEntryName!=name) {
                            pendingEntryName=name
                            pendingEntrySince=now
                        }
                    } else if(detectedSeconds!=null && name.isNotBlank()) {
                        pendingEntryName=""
                        pendingEntrySince=0L
                    }

                    // Existing entries retain the short occlusion fallback. New
                    // entries require a fresh, directly recognized countdown.
                    val seconds=if(isNewEntry) detectedSeconds else detectedSeconds ?: estimateOccludedTimer(now)
                    if(seconds!=null&&(seconds!=lastSentSeconds||name.isNotBlank()&&name!=lastSentName)){
                        lastSentSeconds=seconds
                        if(name.isNotBlank())lastSentName=name
                        if(name==pendingEntryName) {
                            pendingEntryName=""
                            pendingEntrySince=0L
                        }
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

    private fun normalizeName(value:String):String {
        val words=value.lowercase().split(Regex("""[^a-z0-9]+""")).filter { it.isNotBlank() }
        val deduped=words.fold(mutableListOf<String>()) { acc, word ->
            if(acc.lastOrNull()!=word) acc.add(word)
            acc
        }
        return deduped.joinToString("")
    }

    // Compare complete names, not short prefixes: "Poketok" and "Pokewheel"
    // must remain separate even though both begin with "poke".
    private fun namesAreNearMatch(first:String,second:String):Boolean {
        val a=normalizeName(first)
        val b=normalizeName(second)
        if(a.isBlank() || b.isBlank()) return false
        if(a==b) return true
        if(kotlin.math.abs(a.length-b.length)>1) return false
        val distance=editDistance(a,b)
        val longest=maxOf(a.length,b.length)
        return longest>=7 && distance<=1 && distance.toFloat()/longest<=0.12f
    }

    private fun editDistance(a:String,b:String):Int {
        var previous=IntArray(b.length+1) { it }
        for(i in a.indices) {
            val current=IntArray(b.length+1)
            current[0]=i+1
            for(j in b.indices) {
                current[j+1]=minOf(
                    current[j]+1,
                    previous[j+1]+1,
                    previous[j]+if(a[i]==b[j]) 0 else 1
                )
            }
            previous=current
        }
        return previous[b.length]
    }

    private fun stabilizeStreamerName(candidate:String):String {
        if(candidate.isBlank() || candidate.equals("INBOX", ignoreCase=true)) return stableName
        val cleaned=candidate.trim()
        recentNames.addLast(cleaned)
        while(recentNames.size>8) recentNames.removeFirst()

        // Cluster only exact normalized names here. Near-matches are checked
        // against the stable name below, never grouped by a shared prefix.
        val groups=recentNames.groupBy { normalizeName(it) }.filterKeys { it.length>=5 }
        val winner=groups.entries.sortedWith(
            compareByDescending<Map.Entry<String,List<String>>> { it.value.size }
                .thenByDescending { entry -> entry.value.maxOfOrNull { it.length } ?: 0 }
        ).firstOrNull() ?: return stableName
        val proposed=winner.value.maxByOrNull { it.length }.orEmpty()

        if(stableName.isBlank()) {
            if(winner.value.size>=2 || recentNames.size>=4) {
                stableName=proposed
                pendingNameKey=""
                pendingNameCount=0
            }
        } else if(namesAreNearMatch(stableName,proposed)) {
            // Keep the established spelling unless OCR has an exact match;
            // do not append stray words from a neighboring UI label.
            if(normalizeName(proposed)==normalizeName(stableName) && proposed.length>stableName.length) {
                stableName=proposed
            }
            pendingNameKey=""
            pendingNameCount=0
        } else {
            if(winner.key==pendingNameKey) pendingNameCount++ else {
                pendingNameKey=winner.key
                pendingNameCount=1
            }
            if(pendingNameCount>=3) {
                stableName=proposed
                pendingNameKey=""
                pendingNameCount=0
            }
        }
        return stableName
    }

    private fun estimateOccludedTimer(now:Long):Int? {
        if(lastClearTimerSeconds<0 || lastClearTimerAt==0L) return null
        val elapsed=now-lastClearTimerAt
        // Limit prediction to short interruptions; never invent a timer indefinitely.
        if(elapsed !in 0L..10000L) return null
        val remaining=lastClearTimerSeconds-(elapsed/1000L).toInt()
        return remaining.takeIf { it in 0..3600 }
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
            "RANKING","RANKINGS","LEADERBOARD","LIKES","LIKE","SALES","SOLD","SALE",
            "WATCHING","WATCH","JOIN","JOIN NOW","JOIN LIVE","SEND","BATTLE",
            "POPULAR","TRENDING","GUEST","INVITE","MORE","HOLIDAY","INBOX",
            "REIGNING HITS"
        )
        // Remove action text only when it is actually separated from the name.
        val controlWords=Regex("""\b(JOIN(?:\s+NOW)?|FOLLOW|FOLLOWING|SUBSCRIBE|LIVE|SEND)\b.*$""",RegexOption.IGNORE_CASE)
        val candidates=result.textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val b=line.boundingBox ?: return@mapNotNull null
                if(b.top>height*0.20f || b.left>width*0.48f) return@mapNotNull null
                if(b.width()>width*0.46f || b.height()>height*0.09f) return@mapNotNull null

                val raw=line.text.trim().replace(Regex("""\s+""")," ")
                val value=raw.replace(controlWords,"").trim().trimEnd('·','|','-','—',':')
                val compact=value.filter { it.isLetterOrDigit() }
                if(value.length !in 5..24 || compact.length<5) return@mapNotNull null
                if(value.contains(Regex("""\d{1,2}[:：]\d{2}""")) || value.uppercase() in excluded) return@mapNotNull null
                if(value.count { it.isLetter() }<4) return@mapNotNull null
                if(value.split(" ").any { it.uppercase() in excluded }) return@mapNotNull null
                if(value.any { it=='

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
 || it=='%' }) return@mapNotNull null
                // Collapse OCR echo such as "Reigning Reigning Hits".
                val words=value.split(Regex("""\s+""")).filter { it.isNotBlank() }
                val cleaned=words.fold(mutableListOf<String>()) { acc, word ->
                    if(acc.lastOrNull()?.equals(word,ignoreCase=true)!=true) acc.add(word)
                    acc
                }.joinToString(" ")
                if(normalizeName(cleaned).length<5) return@mapNotNull null
                // Larger header text is a stronger streamer-name signal than
                // smaller nearby labels, ranks, counts, or giveaway prompts.
                Triple(b.height(),b.top,b.left to cleaned)
            }
        }
        return candidates.sortedWith(
            compareByDescending<Triple<Int,Int,Pair<Int,String>>> { it.first }
                .thenBy { it.second }
                .thenBy { it.third.first }
        ).firstOrNull()?.third?.second.orEmpty()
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
