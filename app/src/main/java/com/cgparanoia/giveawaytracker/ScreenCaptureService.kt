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
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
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
    // Reusable work buffers for Monitor pink-bag connected-component scans.
    private var pinkMaskScratch = ByteArray(0)
    private var pinkVisitedScratch = IntArray(0)
    private var pinkQueueScratch = IntArray(0)
    private var pinkVisitGeneration = 0
    private var pinkScanInProgress = false
    private var pinkScanCount = 0L
    private var pinkScanSlowCount = 0L
    private var pinkScanSkippedBusy = 0L
    private var lastScanAt = 0L
    private var lastCaptureStatus = ""
    private var lastTimerScanRegionSamples: IntArray? = null
    private var fetchAnimationSignalSent = false
    private var lastCarouselFrameSentAt = 0L

    private fun reportCaptureStatus(status: String) {
        if (status == lastCaptureStatus) return
        lastCaptureStatus = status
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Giveaway auto-detection is on")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, notification)
    }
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
    // Confirm the first timer for a newly recognized HUD stream against the next
    // naturally advancing OCR reading before allowing it to establish a HUD deadline.
    private var pendingInitialHudTimerName = ""
    private var pendingInitialHudTimerSeconds = -1
    private var pendingInitialHudTimerAt = 0L
    private var confirmedInitialHudTimerName = ""
    override fun onCreate() {
        super.onCreate()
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
            .setContentText("Starting screen capture").setSmallIcon(android.R.drawable.ic_menu_view).setOngoing(true).build()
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
            if(bitmap==null){
                reportCaptureStatus("Screen frame conversion failed; waiting for next frame")
                processing=false
                return@setOnImageAvailableListener
            }
            // While Monitor is searching the Inbox LIVE carousel, share a lightweight
            // top-quarter frame so navigation can compare visible avatars with the
            // thumbnails already stored for HUD streams. This does not add another
            // capture session or OCR pass.
            val carouselPrefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            if (carouselPrefs.getBoolean("carousel_thumbnail_scan_active", false) &&
                capturedAt - lastCarouselFrameSentAt >= 180L) {
                try {
                    val stripHeight = (height * 0.25f).toInt().coerceIn(1, height)
                    val strip = Bitmap.createBitmap(bitmap, 0, 0, width, stripHeight)
                    val output = java.io.ByteArrayOutputStream()
                    strip.compress(Bitmap.CompressFormat.JPEG, 72, output)
                    strip.recycle()
                    val frameBytes = output.toByteArray()
                    if (frameBytes.isNotEmpty() && frameBytes.size <= 250000) {
                        sendBroadcast(Intent(ACTION_CAROUSEL_FRAME).setPackage(packageName)
                            .putExtra(EXTRA_CAROUSEL_FRAME, frameBytes)
                            .putExtra(EXTRA_CAROUSEL_FRAME_WIDTH, width)
                            .putExtra(EXTRA_CAROUSEL_FRAME_HEIGHT, stripHeight)
                            .putExtra(EXTRA_CAROUSEL_CAPTURED_AT, capturedAt))
                        lastCarouselFrameSentAt = capturedAt
                    }
                } catch (_: Exception) {
                    // Thumbnail matching is optional; preserve the normal OCR path.
                }
            }
            // Use one OCR result for the whole captured frame. Timer recognition
            // remains full-screen; streamer-name selection and thumbnail extraction
            // are constrained by the saved target rectangle inside that same frame.
            // This preserves the original single-frame timer/name/thumbnail handoff
            // and avoids a second asynchronous OCR pass that could lose the pairing.
            try {
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { fullResult ->
                    try {
                        val target = streamTargetRect(width, height)
                        val timerCandidate = findGiveawayTime(fullResult, width, height)
                        val nameCandidate = findStreamerName(fullResult, width, height, target)
                        reportCaptureStatus(when {
                            timerCandidate != null && nameCandidate.isNotBlank() ->
                                "OCR found timer and channel: $nameCandidate"
                            timerCandidate != null -> "OCR found timer; waiting for channel name"
                            nameCandidate.isNotBlank() -> "OCR found channel; waiting for timer"
                            else -> "OCR active; waiting for giveaway timer and channel"
                        })
                        handleRecognizedFrame(
                            bitmap, fullResult, fullResult, width, height, target, bitmap, capturedAt
                        )
                    } catch (_: Exception) {
                        reportCaptureStatus("Frame processing error; automatically retrying")
                    } finally {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        processing = false
                    }
                }
                .addOnFailureListener {
                    reportCaptureStatus("Text recognition failed; automatically retrying")
                    if (!bitmap.isRecycled) bitmap.recycle()
                    processing = false
                }
            } catch (_: Exception) {
                reportCaptureStatus("OCR could not start; automatically retrying")
                if (!bitmap.isRecycled) bitmap.recycle()
                processing = false
            }
        },handler)
        projection?.registerCallback(object:MediaProjection.Callback(){override fun onStop(){stopSelf()}},handler)
        virtualDisplay=projection?.createVirtualDisplay("GiveawayTimerCapture",width,height,density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,imageReader?.surface,null,handler)
        reportCaptureStatus(
            if (virtualDisplay != null) "Screen capture active; waiting for TikTok frames"
            else "Screen capture could not start"
        )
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
        // Cache the bag result within this captured frame. Monitor can ask for
        // the same timer-adjacent bag in two parts of the frame pipeline.
        var pinkBagScanBounds: Rect? = null
        var pinkBagScanResult: Rect? = null
        var pinkBagScanPerformed = false
        fun pinkBagForTimer(bounds: Rect?): Rect? {
            if (bounds == null) return null
            if (!pinkBagScanPerformed || pinkBagScanBounds != bounds) {
                pinkBagScanBounds = Rect(bounds)
                pinkBagScanResult = findPinkGiveawayBagNearTimer(bitmap, width, height, bounds)
                pinkBagScanPerformed = true
            }
            return pinkBagScanResult
        }
                            if (hasRecommendedLiveBanner(fullResult, height)) {
                                android.util.Log.i("GivvyFetch", "OCR recognized recommended-streams end-of-row notice")
                                sendBroadcast(Intent(TikTokNavigationService.ACTION_FETCH_RECOMMENDED_LIVE_BANNER)
                                    .setPackage(packageName))
                            }
                            val targetRevision = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
                                .getInt("stream_target_revision", 0)
                            if (targetRevision != lastThumbnailTargetRevision) {
                                lastThumbnailName = ""
                                lastThumbnailTargetRevision = targetRevision
                            }
                            val now=SystemClock.elapsedRealtime()
                            val prefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
                            val detectedSeconds=findGiveawayTime(fullResult,width,height)
                            observeFetchGiveawayAnimation(bitmap, width, height, prefs.getBoolean("fetch_giveaway_animation_observation_active", false))

                            // Watch the full Monitor sequence for TikTok's explicit late-entry rejection.
                            // Normalize spaces/punctuation to tolerate small OCR formatting differences.
                            if (prefs.getBoolean("monitor_giveaway_scan_active", false)) {
                                val monitorNoticeText = fullResult.text.lowercase().filter { it.isLetterOrDigit() }
                                if (monitorNoticeText.contains("notenoughtimetojoin") ||
                                    monitorNoticeText.contains("toolatetojointhislivegiveaway")) {
                                    sendBroadcast(Intent(ACTION_MONITOR_NOT_ENOUGH_TIME).setPackage(packageName))
                                }
                            }

                            // Monitor gets one OCR match containing both the recognized
                            // countdown and its exact rectangle. Its optional target region
                            // is independent of the HUD's existing timer/name/thumbnail path.
                            // Detect TikTok's giveaway panel visually: OCR must read
                            // "Send comment" in the bottom third, with a red horizontal
                            // action bar and the white panel behind it.
                            val sendCommentBounds = findMonitorSendCommentBar(fullResult, bitmap, width, height)
                            if (sendCommentBounds != null) {
                                sendBroadcast(Intent(ACTION_MONITOR_SEND_COMMENT_FOUND).setPackage(packageName)
                                    .putExtra(EXTRA_TIMER_LEFT, sendCommentBounds.left)
                                    .putExtra(EXTRA_TIMER_TOP, sendCommentBounds.top)
                                    .putExtra(EXTRA_TIMER_RIGHT, sendCommentBounds.right)
                                    .putExtra(EXTRA_TIMER_BOTTOM, sendCommentBounds.bottom)
                                    .putExtra(EXTRA_CAPTURE_WIDTH, width)
                                    .putExtra(EXTRA_CAPTURE_HEIGHT, height))
                            }

                            // Monitor's pink-bag/countdown recognition is deliberately
                            // gated off during carousel navigation. Navigation enables
                            // this flag only after the requested LIVE has been verified.
                            if (prefs.getBoolean("monitor_giveaway_scan_active", false)) {
                                val monitorMatch=findMonitorGiveawayMatch(fullResult,width,height)
                                val giveawayTimerBounds = monitorMatch?.second ?: findGiveawayTimeBounds(fullResult,width,height)
                                val giveawayBagBounds = giveawayTimerBounds?.let {
                                    pinkBagForTimer(it)
                                }
                                // Monitor only receives a tap target when both the countdown
                                // and the pink giveaway bag are positively identified together.
                                if (monitorMatch != null && giveawayBagBounds != null) {
                                    sendBroadcast(Intent(ACTION_MONITOR_GIVEAWAY_DETECTED).setPackage(packageName)
                                        .putExtra(EXTRA_SECONDS, monitorMatch.first)
                                        .putExtra(EXTRA_TIMER_LEFT, monitorMatch.second.left)
                                        .putExtra(EXTRA_TIMER_TOP, monitorMatch.second.top)
                                        .putExtra(EXTRA_TIMER_RIGHT, monitorMatch.second.right)
                                        .putExtra(EXTRA_TIMER_BOTTOM, monitorMatch.second.bottom)
                                        .putExtra(EXTRA_GIVEAWAY_BAG_LEFT, giveawayBagBounds.left)
                                        .putExtra(EXTRA_GIVEAWAY_BAG_TOP, giveawayBagBounds.top)
                                        .putExtra(EXTRA_GIVEAWAY_BAG_RIGHT, giveawayBagBounds.right)
                                        .putExtra(EXTRA_GIVEAWAY_BAG_BOTTOM, giveawayBagBounds.bottom)
                                        .putExtra(EXTRA_CAPTURED_AT, capturedAt)
                                        .putExtra(EXTRA_CAPTURE_WIDTH, width)
                                        .putExtra(EXTRA_CAPTURE_HEIGHT, height))
                                }
                            }

                            // OCR coordinates stay in full-screen bitmap space. The
                            // target rectangle filters which name line may identify a stream.
                            val rawCandidate = findStreamerName(fullResult, width, height, target)
                            val candidate = canonicalizeKnownOcrAlias(rawCandidate)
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
                                thumbnailKey != lastThumbnailName && !thumbnailAlreadyCached) {
                                // Extract from the same full-screen frame and OCR result,
                                // but reject any avatar crop extending outside the target box.
                                createStreamerThumbnail(
                                    bitmap, fullResult, rawCandidate, width, height, target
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
                            // A new stream's first OCR timer must be corroborated by a
                            // second reading that advances at approximately one second per
                            // second. Reuse the existing ~900ms OCR frames; do not add an
                            // OCR pass or slow any established stream's timer updates.
                            val verifiedInitialTimer = if (isNewEntry && nameConfirmedForThisFrame &&
                                !candidateIsDifferentChannel) {
                                confirmInitialHudTimer(name, detectedSeconds, now)
                            } else null
        
                            // A visible name change is a hard handoff boundary. Do not send
                            // anything until OCR confirms the new name; never use the previous
                            // channel's extrapolated timer during that transition.
                            val seconds=when {
                                candidateIsDifferentChannel -> null
                                !nameConfirmedForThisFrame -> null
                                isNewEntry -> verifiedInitialTimer
                                else -> detectedSeconds ?: estimateOccludedTimer(now)
                            }
                            if (prefs.getBoolean("fetch_running", false) &&
                                nameConfirmedForThisFrame && !candidateIsDifferentChannel && candidate.isNotBlank()) {
                                val probeThumbnail = createStreamerThumbnail(
                                    bitmap, fullResult, rawCandidate, width, height, target
                                )
                                if (probeThumbnail != null) {
                                    sendBroadcast(Intent(ACTION_FETCH_DUPLICATE_CANDIDATE).setPackage(packageName)
                                        .putExtra(EXTRA_STREAMER, name)
                                        .putExtra(EXTRA_THUMBNAIL, probeThumbnail))
                                }
                            }
                            if(seconds!=null && name.isNotBlank() &&
                                (seconds!=lastSentSeconds || name!=lastSentName)) {
                                lastSentSeconds=seconds
                                lastSentName=name
                                if(name==pendingEntryName) {
                                    pendingEntryName=""
                                    pendingEntrySince=0L
                                }
                                val monitorScanActive = prefs.getBoolean("monitor_giveaway_scan_active", false)
                                val timerBounds = findGiveawayTimeBounds(fullResult,width,height)
                                val pinkBagDetected = monitorScanActive && timerBounds?.let {
                                    pinkBagForTimer(it) != null
                                } == true
                                val update = Intent(ACTION_TIMER_DETECTED).setPackage(packageName)
                                    .putExtra(EXTRA_SECONDS,seconds).putExtra(EXTRA_STREAMER,name)
                                    .putExtra(EXTRA_CAPTURED_AT,capturedAt)
                                    .putExtra(EXTRA_PINK_GIVEAWAY_BAG, pinkBagDetected)
                                if (timerBounds != null) {
                                    update.putExtra(EXTRA_TIMER_LEFT, timerBounds.left)
                                        .putExtra(EXTRA_TIMER_TOP, timerBounds.top)
                                        .putExtra(EXTRA_TIMER_RIGHT, timerBounds.right)
                                        .putExtra(EXTRA_TIMER_BOTTOM, timerBounds.bottom)
                                }
                                if (thumbnailBytes != null) {
                                    update.putExtra(EXTRA_THUMBNAIL, thumbnailBytes)
                                    lastThumbnailName = thumbnailKey
                                }
                                sendBroadcast(update)
                                reportCaptureStatus("Timer and channel sent to HUD: $name")
                            }
        
    }


    // Four times as many samples in the existing timer-search region improve
    // sensitivity to localized animation without changing scan boundaries.
    private fun observeFetchGiveawayAnimation(bitmap: Bitmap, width: Int, height: Int, active: Boolean) {
        if (!active) {
            lastTimerScanRegionSamples = null
            fetchAnimationSignalSent = false
            return
        }
        if (fetchAnimationSignalSent || width <= 0 || height <= 0) return
        val columns = 48
        val rows = 36
        val regionWidth = (width * 0.80f).toInt().coerceAtLeast(1)
        val regionHeight = (height * 0.60f).toInt().coerceAtLeast(1)
        val samples = IntArray(columns * rows)
        var index = 0
        for (row in 0 until rows) {
            val y = ((row + 0.5f) * regionHeight / rows).toInt().coerceIn(0, height - 1)
            for (column in 0 until columns) {
                val x = ((column + 0.5f) * regionWidth / columns).toInt().coerceIn(0, width - 1)
                samples[index++] = bitmap.getPixel(x, y)
            }
        }
        val previous = lastTimerScanRegionSamples
        lastTimerScanRegionSamples = samples
        if (previous == null || previous.size != samples.size) return
        var changed = 0
        for (i in samples.indices) {
            val before = previous[i]
            val after = samples[i]
            val difference = maxOf(
                kotlin.math.abs(Color.red(before) - Color.red(after)),
                kotlin.math.abs(Color.green(before) - Color.green(after)),
                kotlin.math.abs(Color.blue(before) - Color.blue(after))
            )
            if (difference >= 45) changed++
        }
        // Keep the original absolute threshold; the denser grid lets small
        // localized motion register without requiring broad screen movement.
        if (changed >= 10) {
            fetchAnimationSignalSent = true
            sendBroadcast(Intent(ACTION_FETCH_GIVEAWAY_ANIMATION_DETECTED).setPackage(packageName))
        }
    }

    private fun imageToBitmap(image:Image):Bitmap?=try{
        val plane=image.planes[0];val buffer=plane.buffer;val stride=plane.pixelStride;val row=plane.rowStride
        val paddedWidth=row/stride;val padded=Bitmap.createBitmap(paddedWidth,image.height,Bitmap.Config.ARGB_8888)
        buffer.rewind();padded.copyPixelsFromBuffer(buffer)
        val cropped=Bitmap.createBitmap(padded,0,0,image.width,image.height);padded.recycle();cropped
    }catch(_:Exception){null}

    private fun hasRecommendedLiveBanner(
        result: com.google.mlkit.vision.text.Text,
        screenHeight: Int
    ): Boolean {
        // TikTok may display "Watch recommended streams" or include "LIVE".
        // The notice can sit below the first 30% on some layouts, so inspect
        // the upper 55% while still excluding most chat text.
        val bannerText = result.textBlocks.flatMap { block -> block.lines }
            .filter { line -> (line.boundingBox?.top ?: screenHeight) <= screenHeight * 0.55f }
            .joinToString(" ") { it.text }
            .lowercase()
            .filter { it.isLetterOrDigit() }
        return bannerText.contains("watchrecommended") && bannerText.contains("stream")
    }

    private fun normalizeChannelName(value:String):String =
        value.lowercase().filter { it.isLetterOrDigit() }

    // Exact, user-identified OCR aliases for iDistroSlabs. Keep this mapping
    // local to the capture pipeline; never broaden global channel matching.
    private fun canonicalizeKnownOcrAlias(value:String):String {
        return when (normalizeChannelName(value)) {
            "oistr", "oistra", "olstr" -> "iDistroSlabs"
            else -> value
        }
    }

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

    private fun confirmInitialHudTimer(name: String, seconds: Int?, now: Long): Int? {
        if (name.isBlank()) return null
        if (confirmedInitialHudTimerName == name) return seconds

        if (seconds == null || seconds <= 0) {
            if (pendingInitialHudTimerName != name) {
                pendingInitialHudTimerName = name
                pendingInitialHudTimerSeconds = -1
                pendingInitialHudTimerAt = 0L
            }
            return null
        }

        val previousName = pendingInitialHudTimerName
        val previousSeconds = pendingInitialHudTimerSeconds
        val elapsed = now - pendingInitialHudTimerAt
        if (previousName != name || previousSeconds <= 0 || elapsed !in 1L..3500L) {
            pendingInitialHudTimerName = name
            pendingInitialHudTimerSeconds = seconds
            pendingInitialHudTimerAt = now
            return null
        }

        val expectedSeconds = previousSeconds - (elapsed / 1000L).toInt()
        if (kotlin.math.abs(seconds - expectedSeconds) <= 2) {
            confirmedInitialHudTimerName = name
            pendingInitialHudTimerName = ""
            pendingInitialHudTimerSeconds = -1
            pendingInitialHudTimerAt = 0L
            return seconds
        }

        // The readings disagree (for example 10:55 followed by 0:54). Treat
        // the latest reading as a fresh candidate, not as a valid HUD timer.
        pendingInitialHudTimerName = name
        pendingInitialHudTimerSeconds = seconds
        pendingInitialHudTimerAt = now
        return null
    }

    private fun estimateOccludedTimer(now:Long):Int? {
        if(lastClearTimerSeconds<0 || lastClearTimerAt==0L) return null
        val elapsed=now-lastClearTimerAt
        // Limit prediction to short interruptions; never invent a timer indefinitely.
        if(elapsed !in 0L..10000L) return null
        val remaining=lastClearTimerSeconds-(elapsed/1000L).toInt()
        return remaining.takeIf { it in 0..3600 }
    }

    /**
     * Finds the actual pink giveaway-bag pixels beside an OCR-confirmed timer.
     * The scan stays tightly anchored to that timer; a connected-component pass
     * returns the bag's own bounds instead of the old broad true/false result.
     */
    private fun findPinkGiveawayBagNearTimer(
        bitmap: Bitmap,
        width: Int,
        height: Int,
        timerBounds: Rect
    ): Rect? {
        // Capture processing is serialized; this guard also protects reusable
        // buffers if a future code path calls the detector concurrently.
        if (pinkScanInProgress) {
            pinkScanSkippedBusy++
            return null
        }
        pinkScanInProgress = true
        val scanStartedAt = SystemClock.elapsedRealtime()
        try {
            val horizontalPad = maxOf(timerBounds.height() * 5, (72f * resources.displayMetrics.density).toInt())
            val verticalPad = maxOf(timerBounds.height() * 2, (28f * resources.displayMetrics.density).toInt())
            val left = (timerBounds.left - horizontalPad).coerceAtLeast(0)
            val top = (timerBounds.top - verticalPad).coerceAtLeast(0)
            val right = (timerBounds.right + horizontalPad).coerceAtMost(width)
            val bottom = (timerBounds.bottom + verticalPad).coerceAtMost(height)
            if (right <= left || bottom <= top) return null

            val sampleStep = 2
            val gridWidth = (right - left + sampleStep - 1) / sampleStep
            val gridHeight = (bottom - top + sampleStep - 1) / sampleStep
            if (gridWidth <= 0 || gridHeight <= 0) return null
            val sampleCount = gridWidth * gridHeight

            // Reuse flat primitive arrays instead of allocating row arrays and a
            // boxed ArrayDeque for every scan. Buffers grow only when needed.
            if (pinkMaskScratch.size < sampleCount) {
                pinkMaskScratch = ByteArray(sampleCount)
                pinkVisitedScratch = IntArray(sampleCount)
                pinkQueueScratch = IntArray(sampleCount)
                pinkVisitGeneration = 0
            }
            val pink = pinkMaskScratch
            val visited = pinkVisitedScratch
            val queue = pinkQueueScratch
            if (pinkVisitGeneration == Int.MAX_VALUE) {
                java.util.Arrays.fill(visited, 0)
                pinkVisitGeneration = 1
            } else {
                pinkVisitGeneration++
            }
            val generation = pinkVisitGeneration

            for (gy in 0 until gridHeight) {
                val y = top + gy * sampleStep
                val rowOffset = gy * gridWidth
                for (gx in 0 until gridWidth) {
                    val pixel = bitmap.getPixel(left + gx * sampleStep, y)
                    val red = Color.red(pixel)
                    val green = Color.green(pixel)
                    val blue = Color.blue(pixel)
                    pink[rowOffset + gx] = if (red >= 170 && blue >= 105 && green <= 175 &&
                        red > green * 1.18f && blue > green * 1.08f) 1 else 0
                }
            }

            val maxBagDimension = maxOf(timerBounds.height() * 4, (36f * resources.displayMetrics.density).toInt())
            var bestBounds: Rect? = null
            var bestCount = 0
            for (startY in 0 until gridHeight) {
                val rowOffset = startY * gridWidth
                for (startX in 0 until gridWidth) {
                    val startIndex = rowOffset + startX
                    if (pink[startIndex].toInt() == 0 || visited[startIndex] == generation) continue
                    var head = 0
                    var tail = 0
                    queue[tail++] = startIndex
                    visited[startIndex] = generation
                    var count = 0
                    var minX = startX
                    var maxX = startX
                    var minY = startY
                    var maxY = startY
                    while (head < tail) {
                        val index = queue[head++]
                        val gx = index % gridWidth
                        val gy = index / gridWidth
                        count++
                        minX = minOf(minX, gx)
                        maxX = maxOf(maxX, gx)
                        minY = minOf(minY, gy)
                        maxY = maxOf(maxY, gy)
                        for (dy in -1..1) {
                            for (dx in -1..1) {
                                if (dx == 0 && dy == 0) continue
                                val nx = gx + dx
                                val ny = gy + dy
                                if (nx !in 0 until gridWidth || ny !in 0 until gridHeight) continue
                                val neighbor = ny * gridWidth + nx
                                if (visited[neighbor] != generation && pink[neighbor].toInt() != 0) {
                                    visited[neighbor] = generation
                                    queue[tail++] = neighbor
                                }
                            }
                        }
                    }
                    if (count < 18) continue
                    val candidate = Rect(
                        left + minX * sampleStep,
                        top + minY * sampleStep,
                        (left + (maxX + 1) * sampleStep).coerceAtMost(right),
                        (top + (maxY + 1) * sampleStep).coerceAtMost(bottom)
                    )
                    if (candidate.width() <= 0 || candidate.height() <= 0 ||
                        candidate.width() > maxBagDimension || candidate.height() > maxBagDimension) continue
                    val aspect = candidate.width().toFloat() / candidate.height().coerceAtLeast(1)
                    if (aspect !in 0.35f..2.8f) continue
                    if (count > bestCount) {
                        bestCount = count
                        bestBounds = candidate
                    }
                }
            }
            return bestBounds
        } finally {
            pinkScanInProgress = false
            pinkScanCount++
            val elapsed = SystemClock.elapsedRealtime() - scanStartedAt
            if (elapsed >= 120L) pinkScanSlowCount++
            if (elapsed >= 120L || pinkScanCount % 30L == 0L) {
                android.util.Log.d(
                    "GivvyPinkBag",
                    "scans=" + pinkScanCount + " slow=" + pinkScanSlowCount +
                        " busySkips=" + pinkScanSkippedBusy + " lastMs=" + elapsed
                )
            }
        }
    }

    private fun findMonitorSendCommentBar(
        result: com.google.mlkit.vision.text.Text,
        bitmap: Bitmap,
        width: Int,
        height: Int
    ): Rect? {
        val candidates = result.textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val bounds = line.boundingBox ?: return@mapNotNull null
                val label = line.text.lowercase().filter { it.isLetterOrDigit() }
                if (!label.contains("sendcomment")) return@mapNotNull null
                if (bounds.centerY() < height * 2f / 3f) return@mapNotNull null
                if (!hasRedHorizontalSendCommentBar(bitmap, bounds, width, height)) {
                    return@mapNotNull null
                }
                if (!hasWhiteGiveawayPanelAbove(bitmap, bounds, width, height)) {
                    return@mapNotNull null
                }
                Rect(bounds)
            }
        }
        return candidates.maxByOrNull { it.centerY() }
    }

    private fun hasRedHorizontalSendCommentBar(
        bitmap: Bitmap,
        textBounds: Rect,
        width: Int,
        height: Int
    ): Boolean {
        val yPadding = maxOf(6, textBounds.height() / 2)
        val top = (textBounds.top - yPadding).coerceAtLeast(0)
        val bottom = (textBounds.bottom + yPadding).coerceAtMost(height - 1)
        val left = (width * 0.05f).toInt().coerceAtLeast(0)
        val right = (width * 0.95f).toInt().coerceAtMost(width - 1)
        val xStep = maxOf(1, width / 300)
        val yStep = maxOf(1, (bottom - top + 1) / 7)
        var bestRatio = 0f
        for (y in top..bottom step yStep) {
            var redPixels = 0
            var samples = 0
            for (x in left..right step xStep) {
                val pixel = bitmap.getPixel(x, y)
                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blue = Color.blue(pixel)
                if (red >= 160 && red > green * 1.35f && red > blue * 1.35f &&
                    green < 135 && blue < 135) {
                    redPixels++
                }
                samples++
            }
            if (samples > 0) bestRatio = maxOf(bestRatio, redPixels.toFloat() / samples)
        }
        return bestRatio >= 0.22f
    }

    private fun hasWhiteGiveawayPanelAbove(
        bitmap: Bitmap,
        textBounds: Rect,
        width: Int,
        height: Int
    ): Boolean {
        val top = maxOf((height * 0.38f).toInt(), textBounds.top - (height * 0.24f).toInt())
        val bottom = (textBounds.top - maxOf(2, textBounds.height() / 2)).coerceAtLeast(top + 1)
        val left = (width * 0.08f).toInt().coerceAtLeast(0)
        val right = (width * 0.92f).toInt().coerceAtMost(width - 1)
        if (right <= left || bottom <= top) return false
        val xStep = maxOf(1, width / 32)
        val yStep = maxOf(1, (bottom - top) / 12)
        var whitePixels = 0
        var samples = 0
        for (y in top until bottom step yStep) {
            for (x in left..right step xStep) {
                val pixel = bitmap.getPixel(x, y)
                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blue = Color.blue(pixel)
                if (red > 205 && green > 205 && blue > 205 &&
                    maxOf(red, green, blue) - minOf(red, green, blue) < 38) {
                    whitePixels++
                }
                samples++
            }
        }
        return samples > 0 && whitePixels.toFloat() / samples >= 0.20f
    }

    private fun findMonitorGiveawayMatch(
        result:com.google.mlkit.vision.text.Text,width:Int,height:Int
    ):Pair<Int,Rect>? {
        // Match the same upper-left timer region used by Stream-to-HUD. The
        // pink-bag detector then narrows this to the giveaway tab itself.
        val pattern=Regex("""(?<!\d)([0-5]?\d)\s*[:：]\s*([0-5]\d)(?!\d)""")
        val candidates=result.textBlocks.flatMap { block -> block.lines.mapNotNull { line ->
            val bounds=line.boundingBox ?: return@mapNotNull null
            if(bounds.left>width*0.80f || bounds.top>height*0.60f) return@mapNotNull null
            val match=pattern.find(line.text) ?: return@mapNotNull null
            val minutes=match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val seconds=match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val total=minutes*60+seconds
            if(total in 1..3600) Triple(bounds.top,bounds.left,Pair(total,Rect(bounds))) else null
        } }
        return candidates.minWithOrNull(compareBy<Triple<Int,Int,Pair<Int,Rect>>> { it.first }.thenBy { it.second })?.third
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

    private fun findGiveawayTimeBounds(
        result: com.google.mlkit.vision.text.Text,
        width: Int,
        height: Int
    ): Rect? {
        val pattern = Regex("""(?<!\d)([0-5]?\d)\s*[:：]\s*([0-5]\d)(?!\d)""")
        val candidates = result.textBlocks.flatMap { block -> block.lines.mapNotNull { line ->
            val bounds = line.boundingBox ?: return@mapNotNull null
            if (bounds.left > width * 0.80f || bounds.top > height * 0.60f) return@mapNotNull null
            val match = pattern.find(line.text) ?: return@mapNotNull null
            val minutes = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val seconds = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val total = minutes * 60 + seconds
            if (total in 1..3600) Triple(bounds.top, bounds.left, Rect(bounds)) else null
        } }
        return candidates.minWithOrNull(
            compareBy<Triple<Int, Int, Rect>> { it.first }.thenBy { it.second }
        )?.third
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
        // Reduce the tight Build 343 crop by one additional dp while
        // retaining its established 2dp right/down alignment.
        val oneDp = (density + 0.5f).toInt()
        val side = (maxOf(lineHeight * 2.4f, 40f * density)
            .toInt().coerceIn((40f * density).toInt(), (72f * density).toInt()) - (oneDp * 2))
            .coerceAtLeast(1)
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
    override fun onDestroy(){virtualDisplay?.release();imageReader?.close();projection?.stop();worker?.quitSafely();try{recognizer.close()}catch(_:Exception){};super.onDestroy()}
    override fun onBind(intent:Intent?):IBinder?=null
    companion object{
        const val ACTION_TIMER_DETECTED="com.cgparanoia.giveawaytracker.TIMER_DETECTED"
        const val ACTION_MONITOR_GIVEAWAY_DETECTED="com.cgparanoia.giveawaytracker.MONITOR_GIVEAWAY_DETECTED"
        const val ACTION_MONITOR_SEND_COMMENT_FOUND="com.cgparanoia.giveawaytracker.MONITOR_SEND_COMMENT_FOUND"
        const val ACTION_MONITOR_NOT_ENOUGH_TIME="com.cgparanoia.giveawaytracker.MONITOR_NOT_ENOUGH_TIME"
        const val ACTION_FETCH_DUPLICATE_CANDIDATE="com.cgparanoia.giveawaytracker.FETCH_DUPLICATE_CANDIDATE"
        const val ACTION_CAROUSEL_FRAME="com.cgparanoia.giveawaytracker.CAROUSEL_FRAME"
        const val ACTION_FETCH_GIVEAWAY_ANIMATION_DETECTED="com.cgparanoia.giveawaytracker.FETCH_GIVEAWAY_ANIMATION_DETECTED"
        const val ACTION_STOP="com.cgparanoia.giveawaytracker.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE="capture_result_code"
        const val EXTRA_DATA="capture_data"
        const val EXTRA_SECONDS="timer_seconds"
        const val EXTRA_PINK_GIVEAWAY_BAG="pink_giveaway_bag_detected"
        const val EXTRA_CAPTURED_AT="timer_captured_at_elapsed_realtime"
        const val EXTRA_TIMER_LEFT="giveaway_timer_left"
        const val EXTRA_TIMER_TOP="giveaway_timer_top"
        const val EXTRA_TIMER_RIGHT="giveaway_timer_right"
        const val EXTRA_TIMER_BOTTOM="giveaway_timer_bottom"
        const val EXTRA_GIVEAWAY_BAG_LEFT="giveaway_bag_left"
        const val EXTRA_GIVEAWAY_BAG_TOP="giveaway_bag_top"
        const val EXTRA_GIVEAWAY_BAG_RIGHT="giveaway_bag_right"
        const val EXTRA_GIVEAWAY_BAG_BOTTOM="giveaway_bag_bottom"
        const val EXTRA_CAPTURE_WIDTH="giveaway_capture_width"
        const val EXTRA_CAPTURE_HEIGHT="giveaway_capture_height"
        const val EXTRA_STREAMER="streamer_name"
        const val EXTRA_THUMBNAIL="streamer_thumbnail"
        const val EXTRA_CAROUSEL_FRAME="carousel_frame"
        const val EXTRA_CAROUSEL_FRAME_WIDTH="carousel_frame_width"
        const val EXTRA_CAROUSEL_FRAME_HEIGHT="carousel_frame_height"
        const val EXTRA_CAROUSEL_CAPTURED_AT="carousel_frame_captured_at"
        private const val CHANNEL_ID="giveaway_capture"
        private const val NOTIFICATION_ID=2
    }
}
