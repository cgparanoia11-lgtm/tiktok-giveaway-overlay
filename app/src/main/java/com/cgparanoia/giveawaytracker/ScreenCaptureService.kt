package com.cgparanoia.giveawaytracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
    private var lastThumbnailName = ""
    private var lastThumbnailTargetRevision = -1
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
    private var pendingTimerCandidateKey = ""
    private var pendingTimerSeconds = -1
    private var pendingTimerAt = 0L
    // Timestamp the request so only a screen frame captured after the tap can answer it.
    @Volatile private var manualAddRequestedAt = 0L
    private val manualAddReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            manualAddRequestedAt = SystemClock.elapsedRealtime()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter(ACTION_MANUAL_ADD_REQUEST)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(manualAddReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(manualAddReceiver, filter)
    }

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
            val capturedAt=SystemClock.elapsedRealtime()
            processing=true;lastScanAt=now
            val bitmap=imageToBitmap(image);image.close()
            if(bitmap==null){processing=false;return@setOnImageAvailableListener}
            recognizer.process(InputImage.fromBitmap(bitmap,0))
                .addOnSuccessListener { fullResult ->
                    val target = streamTargetRect(width, height)
                    if (target == null) {
                        handleRecognizedFrame(bitmap, fullResult, fullResult, width, height, null, bitmap, capturedAt)
                        bitmap.recycle()
                        processing = false
                    } else {
                        val targetBitmap = try {
                            Bitmap.createBitmap(bitmap, target.left, target.top, target.width(), target.height())
                        } catch (_: Exception) {
                            null
                        }
                        if (targetBitmap == null) {
                            handleRecognizedFrame(bitmap, fullResult, null, width, height, target, null, capturedAt)
                            bitmap.recycle()
                            processing = false
                        } else {
                            recognizer.process(InputImage.fromBitmap(targetBitmap, 0))
                                .addOnSuccessListener { streamResult ->
                                    handleRecognizedFrame(bitmap, fullResult, streamResult, width, height, target, targetBitmap, capturedAt)
                                }
                                .addOnFailureListener {
                                    handleRecognizedFrame(bitmap, fullResult, null, width, height, target, targetBitmap, capturedAt)
                                }
                                .addOnCompleteListener {
                                    targetBitmap.recycle()
                                    bitmap.recycle()
                                    processing = false
                                }
                        }
                    }
                }
                .addOnFailureListener {
                    bitmap.recycle()
                    processing = false
                }
        },handler)
        projection?.registerCallback(object:MediaProjection.Callback(){override fun onStop(){stopSelf()}},handler)
        virtualDisplay=projection?.createVirtualDisplay("GiveawayTimerCapture",width,height,density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,imageReader?.surface,null,handler)
    }

    private fun handleRecognizedFrame(
        bitmap: Bitmap,
        fullResult: com.google.mlkit.vision.text.Text,
        streamResult: com.google.mlkit.vision.text.Text?,
        width: Int,
        height: Int,
        target: android.graphics.Rect?,
        streamBitmap: Bitmap?,
        capturedAt: Long
    ) {
                            val targetRevision = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
                                .getInt("stream_target_revision", 0)
                            if (targetRevision != lastThumbnailTargetRevision) {
                                lastThumbnailName = ""
                                lastThumbnailTargetRevision = targetRevision
                            }
                            val now=SystemClock.elapsedRealtime()
                            val detectedSeconds=findGiveawayTime(fullResult,width,height)
                            
                            val candidate = if (target != null && streamResult != null) {
                    findStreamerName(streamResult, target.width(), target.height(), android.graphics.Rect(0, 0, target.width(), target.height()))
                } else if (target == null) {
                    findStreamerName(fullResult, width, height, null)
                } else ""
                            val candidateKey=normalizeChannelName(candidate)
                            if(candidateKey.isNotBlank()) {
                                val samePendingCandidate=pendingTimerCandidateKey.isNotBlank() && namesLikelySameChannel(pendingTimerCandidateKey,candidateKey)
                                if(!samePendingCandidate) { pendingTimerSeconds=-1; pendingTimerAt=0L }
                                pendingTimerCandidateKey=candidateKey
                                if(detectedSeconds!=null) { pendingTimerSeconds=detectedSeconds; pendingTimerAt=now }
                            }
                            val name=if(target!=null && candidate.isBlank()) {
                                resetStreamerNameStabilizer()
                                ""
                            } else stabilizeStreamerName(candidate)
                            val thumbnailKey = normalizeChannelName(name)
                            val thumbnailAlreadyCached = thumbnailKey.isNotBlank() &&
                                getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
                                    .contains("thumbnail_v4_$thumbnailKey")
                            val thumbnailBytes = if (name.isNotBlank() && candidate.isNotBlank() &&
                                streamBitmap != null && streamResult != null &&
                                thumbnailKey != lastThumbnailName && !thumbnailAlreadyCached) {
                                // Use the exact same bitmap and OCR coordinate space that produced
                                // the stream name. When targeting is enabled, this bitmap is the
                                // selected screen crop, so thumbnail pixels outside it are
                                // physically unavailable to this routine.
                                createStreamerThumbnail(
                                    streamBitmap,
                                    streamResult,
                                    candidate,
                                    streamBitmap.width,
                                    streamBitmap.height,
                                    android.graphics.Rect(0, 0, streamBitmap.width, streamBitmap.height)
                                )
                            } else null
                            val stableKey=normalizeChannelName(name)
        
                            // During a channel switch the name stabilizer intentionally holds
                            // the previous name for a few scans. Never pair that old name with
                            // a timer read from the newly opened Live.
                            val candidateIsDifferentChannel=candidateKey.isNotBlank() &&
                                stableKey.isNotBlank() &&
                                !namesLikelySameChannel(candidateKey,stableKey)
                            val nameConfirmedForThisFrame=candidateKey.isNotBlank() &&
                                stableKey.isNotBlank() &&
                                namesLikelySameChannel(candidateKey,stableKey)
                            val pendingTimerAge=now-pendingTimerAt
                            val recentCandidateTimer=if(pendingTimerCandidateKey.isNotBlank() &&
                                namesLikelySameChannel(pendingTimerCandidateKey,candidateKey) &&
                                pendingTimerSeconds>0 && pendingTimerAge in 0L..5000L) {
                                (pendingTimerSeconds-(pendingTimerAge/1000L).toInt()).takeIf { it>0 }
                            } else null
        
                            // Only refresh the occlusion fallback when the visible name agrees
                            // with the stabilized channel. This prevents another Live's timer
                            // from becoming the fallback timer for the previous streamer.
                            if(detectedSeconds!=null && nameConfirmedForThisFrame && !candidateIsDifferentChannel) {
                                lastClearTimerSeconds=detectedSeconds
                                lastClearTimerAt=now
                            }
        
                            val isNewEntry=name.isNotBlank() && name!=lastSentName
                            if(isNewEntry && detectedSeconds==null) {
                                if(pendingEntryName!=name) {
                                    pendingEntryName=name
                                    pendingEntrySince=now
                                }
                            } else if(detectedSeconds!=null && nameConfirmedForThisFrame) {
                                pendingEntryName=""
                                pendingEntrySince=0L
                            }
        
                            // A visible name change is a hard handoff boundary. Do not send
                            // anything until OCR confirms the new name; never use the previous
                            // channel's extrapolated timer during that transition.
                            val seconds=when {
                                candidateIsDifferentChannel -> null
                                !nameConfirmedForThisFrame -> null
                                isNewEntry -> detectedSeconds ?: recentCandidateTimer
                                else -> detectedSeconds ?: estimateOccludedTimer(now)
                            }
                            // Manual add is answered from a newly captured frame and the same
                            // stabilized-name / channel-confirmation checks used by auto detection.
                            val requestedAt=manualAddRequestedAt
                            if(requestedAt!=0L && requestedAt<=capturedAt) {
                                manualAddRequestedAt=0L
                                val manualSeconds=if(nameConfirmedForThisFrame && !candidateIsDifferentChannel) seconds ?: -1 else -1
                                val response=Intent(ACTION_MANUAL_ADD_RESULT).setPackage(packageName)
                                    .putExtra(EXTRA_STREAMER,if(manualSeconds>0) name else "")
                                    .putExtra(EXTRA_SECONDS,manualSeconds)
                                    .putExtra(EXTRA_CAPTURED_AT,capturedAt)
                                sendBroadcast(response)
                            }
                            if(seconds!=null && name.isNotBlank() &&
                                (seconds!=lastSentSeconds || name!=lastSentName)) {
                                lastSentSeconds=seconds
                                lastSentName=name
                                if(name==pendingEntryName) {
                                    pendingEntryName=""
                                    pendingEntrySince=0L
                                }
                                val update = Intent(ACTION_TIMER_DETECTED).setPackage(packageName)
                                    .putExtra(EXTRA_SECONDS,seconds).putExtra(EXTRA_STREAMER,name)
                                    .putExtra(EXTRA_CAPTURED_AT,capturedAt)
                                if (thumbnailBytes != null) {
                                    update.putExtra(EXTRA_THUMBNAIL, thumbnailBytes)
                                    lastThumbnailName = thumbnailKey
                                }
                                sendBroadcast(update)
                            }
        
    }

    private fun imageToBitmap(image:Image):Bitmap?=try{
        val plane=image.planes[0];val buffer=plane.buffer;val stride=plane.pixelStride;val row=plane.rowStride
        val paddedWidth=row/stride;val padded=Bitmap.createBitmap(paddedWidth,image.height,Bitmap.Config.ARGB_8888)
        buffer.rewind();padded.copyPixelsFromBuffer(buffer)
        val cropped=Bitmap.createBitmap(padded,0,0,image.width,image.height);padded.recycle();cropped
    }catch(_:Exception){null}

    private fun normalizeChannelName(value:String):String =
        value.lowercase().filter { it.isLetterOrDigit() }

    // Permit only tiny OCR variations. Do not use broad prefix matching:
    // names such as poketok and pokewheel must remain distinct.
    private fun namesLikelySameChannel(first:String,second:String):Boolean {
        if(first==second)return true
        // Short creator names still need OCR tolerance; the one-edit limit below
        // keeps unrelated names such as PokeTower and PokeTok separate.
        if(first.length<5 || second.length<5)return false
        if(kotlin.math.abs(first.length-second.length)>1)return false
        var previous=IntArray(second.length+1){it}
        for(i in first.indices) {
            val current=IntArray(second.length+1)
            current[0]=i+1
            var rowMin=current[0]
            for(j in second.indices) {
                val cost=if(first[i]==second[j])0 else 1
                current[j+1]=minOf(current[j]+1,previous[j+1]+1,previous[j]+cost)
                rowMin=minOf(rowMin,current[j+1])
            }
            if(rowMin>1)return false
            previous=current
        }
        return previous[second.length]<=1
    }

    private fun stabilizeStreamerName(candidate:String):String {
        if(candidate.isBlank() || candidate.equals("INBOX", ignoreCase=true)) return stableName
        recentNames.addLast(candidate.trim())
        while(recentNames.size>8) recentNames.removeFirst()

        fun key(value:String):String = value.lowercase().filter { it.isLetterOrDigit() }
        // Cluster near-identical OCR readings (one edit apart) so a creator name
        // that ML Kit alternates between, e.g. a clean read and one mistyped
        // character can still stabilize. This is deliberately NOT prefix
        // matching: materially different names such as PokeTower/PokeTok stay
        // in separate clusters.
        val clusters=mutableListOf<MutableList<String>>()
        recentNames.filter { key(it).length>=5 }.forEach { reading ->
            val readingKey=key(reading)
            val cluster=clusters.firstOrNull { existing ->
                existing.any { namesLikelySameChannel(key(it),readingKey) }
            }
            if(cluster==null) clusters.add(mutableListOf(reading))
            else cluster.add(reading)
        }
        val winner=clusters.sortedWith(
            compareByDescending<MutableList<String>> { it.size }
                .thenByDescending { cluster ->
                    cluster.groupingBy { key(it) }.eachCount().values.maxOrNull() ?: 0
                }
        ).firstOrNull() ?: return stableName
        // Choose the most frequently read spelling. On a tie, prefer the
        // shorter spelling so a one-character OCR prefix cannot become canonical.
        val spellingCounts=winner.groupingBy { key(it) }.eachCount()
        val winnerKey=spellingCounts.entries.sortedWith(
            compareByDescending<Map.Entry<String,Int>> { it.value }
                .thenBy { it.key.length }
        ).first().key
        val proposed=winner.first { key(it)==winnerKey }

        if(stableName.isBlank()) {
            // Do not promote a one-off screen-text fragment just because several
            // scans have occurred. Require the exact normalized candidate to be
            // independently read in at least three frames before accepting a
            // first channel name. Near-match clustering remains useful after a
            // channel has already been established.
            val exactReadCount=spellingCounts[winnerKey] ?: 0
            if(exactReadCount>=3) {
                stableName=proposed
                pendingNameKey=""
                pendingNameCount=0
            }
        } else {
            val currentKey=key(stableName)
            if(namesLikelySameChannel(winnerKey,currentKey)) {
                stableName=proposed
                pendingNameKey=""
                pendingNameCount=0
            } else {
                if(winnerKey==pendingNameKey) pendingNameCount++ else {
                    pendingNameKey=winnerKey
                    pendingNameCount=1
                }
                if(pendingNameCount>=3) {
                    stableName=proposed
                    pendingNameKey=""
                    pendingNameCount=0
                }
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

    private fun streamTargetRect(width:Int,height:Int):android.graphics.Rect? {
        val prefs=getSharedPreferences("overlay_settings",Context.MODE_PRIVATE)
        if(!prefs.getBoolean("stream_target_saved",false))return null
        val left=prefs.getInt("stream_target_left",0)/10000f
        val top=prefs.getInt("stream_target_top",0)/10000f
        val right=prefs.getInt("stream_target_right",10000)/10000f
        val bottom=prefs.getInt("stream_target_bottom",10000)/10000f
        val rect=android.graphics.Rect(
            (left*width).toInt().coerceIn(0,width),
            (top*height).toInt().coerceIn(0,height),
            (right*width).toInt().coerceIn(0,width),
            (bottom*height).toInt().coerceIn(0,height)
        )
        return rect.takeIf { it.width()>0 && it.height()>0 }
    }

    private fun resetStreamerNameStabilizer() {
        recentNames.clear()
        stableName=""
        pendingNameKey=""
        pendingNameCount=0
    }

    private fun findStreamerName(
        result:com.google.mlkit.vision.text.Text,
        width:Int,
        height:Int,
        target:android.graphics.Rect?=null
    ):String {
        val excluded=setOf(
            "LIVE","FOLLOWING","FOR YOU","TIKTOK","SHARE","GIFT",
            "COMMENTS","SUBSCRIBE","FOLLOW","VIEWER","VIEWERS","TOP","RANK",
            "RANKING","RANKINGS","LEADERBOARD","LIKES","LIKE","SALES","SOLD","SALE",
            "WATCHING","WATCH","JOIN","JOIN NOW","JOIN LIVE","SEND","BATTLE",
            "POPULAR","TRENDING","GUEST","INVITE","MORE","HOLIDAY","INBOX"
        )
        // Use the known broader header scan rather than comparing every line's
        // font height against unrelated UI text. TikTok layouts vary by device.
        val controlWords=Regex("""\b(JOIN(?:\s+NOW)?|FOLLOW|FOLLOWING|SUBSCRIBE|LIVE|SEND)\b.*$""",RegexOption.IGNORE_CASE)
        val candidates=result.textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val b=line.boundingBox ?: return@mapNotNull null
                if(target!=null && !target.contains(b)) return@mapNotNull null
                if(target==null && (b.top>height*0.23f || b.left>width*0.55f)) return@mapNotNull null
                if(b.width()>width*0.55f || b.height()>height*0.10f) return@mapNotNull null

                val raw=line.text.trim().replace(Regex("""\s+""")," ")
                // TikTok/OCR can pick up a separate stray initial just before
                // the actual handle (for example "R goated"). Drop only an
                // isolated one-letter leading token; preserve normal usernames.
                val value=raw.replace(controlWords,"").trim().trimEnd('·','|','-','—',':')
                    .replace(Regex("""^[A-Za-z]\s+(?=[A-Za-z0-9]{4,})"""),"").trim()
                val compact=value.filter { it.isLetterOrDigit() }
                if(value.length !in 4..32 || compact.length<4) return@mapNotNull null
                if(value.contains(Regex("""\d{1,2}[:：]\d{2}""")) || value.uppercase() in excluded) return@mapNotNull null
                if(value.count { it.isLetter() }<4) return@mapNotNull null
                if(value.split(" ").any { it.uppercase() in excluded }) return@mapNotNull null
                if(value.any { it=='$' || it=='%' }) return@mapNotNull null
                Triple(b.top,b.left,value)
            }
        }
        return candidates.sortedWith(compareBy<Triple<Int,Int,String>> { it.first }.thenBy { it.second })
            .firstOrNull()?.third.orEmpty()
    }

    // Capture only the small avatar immediately to the left of the recognized
    // streamer-name text. This is optional metadata; OCR/timer decisions do not depend on it.
    private fun createStreamerThumbnail(
        screen: Bitmap,
        result: com.google.mlkit.vision.text.Text,
        candidate: String,
        width: Int,
        height: Int,
        target: android.graphics.Rect? = null
    ): ByteArray? {
      return try {
        val wanted = normalizeChannelName(candidate)
        val line = result.textBlocks.flatMap { it.lines }.filter { item ->
            val bounds = item.boundingBox ?: return@filter false
            val actual = normalizeChannelName(item.text)
            val insideTarget = if (target != null) target.contains(bounds)
                else bounds.top <= height * 0.23f && bounds.left <= width * 0.55f
            insideTarget && wanted.length >= 4 && actual.contains(wanted)
        }.minByOrNull { item ->
            kotlin.math.abs(normalizeChannelName(item.text).length - wanted.length)
        } ?: return null
        val bounds = line.boundingBox ?: return null
        // TikTok's header avatar is left of the creator name, but its center
        // sits noticeably LOWER than the OCR text-line center. Use the text
        // height to estimate the avatar diameter and apply that measured
        // vertical relationship instead of centering the crop on the text.
        val density = resources.displayMetrics.density
        val lineHeight = bounds.height().toFloat()
        val side = maxOf(lineHeight * 2.4f, 40f * density)
            .toInt().coerceIn((40f * density).toInt(), (72f * density).toInt())
        val gap = (6f * density).toInt()
        val offset = (2f * density).toInt()
        val left = bounds.left - side - gap + offset
        val avatarCenterY = bounds.centerY() + lineHeight * 0.45f
        val top = (avatarCenterY - side / 2f).toInt() + offset
        if (left < 0 || top < 0 || left + side > screen.width || top + side > screen.height) return null
        if (target != null && (left < target.left || top < target.top ||
            left + side > target.right || top + side > target.bottom)) return null
        val crop = Bitmap.createBitmap(screen, left, top, side, side)
        val output = java.io.ByteArrayOutputStream()
        crop.compress(Bitmap.CompressFormat.JPEG, 78, output)
        crop.recycle()
        output.toByteArray().takeIf { it.isNotEmpty() && it.size <= 18000 }
      } catch (_: Exception) {
        null
      }
    }

    private fun createNotificationChannel(){if(Build.VERSION.SDK_INT>=26){
        val manager=getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID,"Giveaway auto-detection",NotificationManager.IMPORTANCE_LOW))
    }}
    override fun onDestroy(){try{unregisterReceiver(manualAddReceiver)}catch(_:Exception){};virtualDisplay?.release();imageReader?.close();projection?.stop();worker?.quitSafely();try{recognizer.close()}catch(_:Exception){};super.onDestroy()}
    override fun onBind(intent:Intent?):IBinder?=null
    companion object{
        const val ACTION_TIMER_DETECTED="com.cgparanoia.giveawaytracker.TIMER_DETECTED"
        const val ACTION_MANUAL_ADD_REQUEST="com.cgparanoia.giveawaytracker.MANUAL_ADD_REQUEST"
        const val ACTION_MANUAL_ADD_RESULT="com.cgparanoia.giveawaytracker.MANUAL_ADD_RESULT"
        const val ACTION_STOP="com.cgparanoia.giveawaytracker.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE="capture_result_code"
        const val EXTRA_DATA="capture_data"
        const val EXTRA_SECONDS="timer_seconds"
        const val EXTRA_CAPTURED_AT="timer_captured_at_elapsed_realtime"
        const val EXTRA_STREAMER="streamer_name"
        const val EXTRA_THUMBNAIL="streamer_thumbnail"
        private const val CHANNEL_ID="giveaway_capture"
        private const val NOTIFICATION_ID=2
    }
}
