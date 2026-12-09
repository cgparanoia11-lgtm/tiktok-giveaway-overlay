package com.cgparanoia.giveawaytracker

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import android.view.Display
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executor
import android.graphics.Path
import android.accessibilityservice.GestureDescription
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.KeyEvent
import android.widget.Toast

class TikTokNavigationService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var targetName = ""
    private var pendingIdentityName = ""
    private var pendingIdentityUntil = 0L
    private var step = Step.IDLE
    private var lastNavigationRequestAt = 0L
    // Keep the original thumbnail request alive while TikTok cold-starts.
    private var coldLaunchPending = false
    private var coldLaunchHandoffStarted = false
    @Volatile private var refreshObservationActive = false
    @Volatile private var refreshIndicatorSeen = false
    private var refreshGestureCompleted = false
    private var refreshStartedAt = 0L
    // Soft scan watches the Accessibility tree during the active carousel drag.
    // It records a candidate only; fresh post-gesture verification owns all taps.
    private var softScanPollingActive = false
    private var softScanCandidateFound = false
    // Diagnostic-only capture of accessibility labels exposed in the saved carousel area.
    private val carouselDiagnosticLines = linkedSetOf<String>()
    // Visual-only diagnostic: capture carousel crops through Accessibility screenshots,
    // run ML Kit OCR on each frame, and save the crops locally for user review.
    private val carouselVisualRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val carouselVisualLines = linkedSetOf<String>()
    private val carouselVisualErrors = linkedSetOf<String>()
    private var carouselVisualCaptureAttempts = 0
    private var carouselVisualSavedCount = 0
    private var lastCarouselVisualCaptureAt = 0L
    private val softScanPollRunnable = object : Runnable {
        override fun run() {
            if (!softScanPollingActive || step != Step.OPEN_INBOX) return
            val root = rootInActiveWindow
            if (root != null && root.packageName?.toString() == TIKTOK_PACKAGE) {
                recordCarouselDiagnosticSnapshot(root)
            }
            if (root != null && root.packageName?.toString() == TIKTOK_PACKAGE &&
                findInboxNameBounds(root) != null) {
                softScanCandidateFound = true
                softScanPollingActive = false
                toast("Possible target spotted during swipe; checking after the carousel settles…")
                return
            }
            handler.postDelayed(this, 40L)
        }
    }

    private enum class Step { IDLE, OPEN_INBOX, OPEN_INBOX_SEARCH, ENTER_QUERY, SELECT_RESULT, OPEN_CREATOR_PROFILE, OPEN_LIVE, VERIFY_LIVE, OPEN_SAVED_LIVE }

    private val identityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_CAPTURE_IDENTITY) return
            val name = intent.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
            if (name.isBlank()) return
            pendingIdentityName = name
            pendingIdentityUntil = android.os.SystemClock.elapsedRealtime() + 6500L
            captureVisibleIdentity()
        }
    }

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_NAVIGATE) return
            val name = intent.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
            if (name.isBlank()) {
                toast("No stream name is available")
                return
            }
            toast("Goblin navigation received: $name")
            beginNavigation(name)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        val filter = IntentFilter(ACTION_NAVIGATE)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(requestReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(identityReceiver, IntentFilter(ACTION_CAPTURE_IDENTITY), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(requestReceiver, filter)
            @Suppress("DEPRECATION")
            registerReceiver(identityReceiver, IntentFilter(ACTION_CAPTURE_IDENTITY))
        }
    }

    private fun beginNavigation(name: String) {
        val requestedName = name.replace(Regex("[.…]+\\s*$"), "").trim()
        if (requestedName.isBlank()) {
            fail("The stream name only contained an ellipsis")
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (step != Step.IDLE && normalize(requestedName) == normalize(targetName)) {
            toast("Already switching to $targetName…")
            return
        }
        if (normalize(requestedName) == normalize(targetName) &&
            now - lastNavigationRequestAt < 1400L) return

        handler.removeCallbacksAndMessages(null)
        targetName = requestedName
        carouselDiagnosticLines.clear()
        carouselVisualLines.clear()
        carouselVisualErrors.clear()
        carouselVisualCaptureAttempts = 0
        carouselVisualSavedCount = 0
        lastCarouselVisualCaptureAt = 0L
        lastNavigationRequestAt = now
        step = Step.OPEN_INBOX
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        if (!isTikTokForeground()) {
            launchTikTokForNavigation()
            return
        }
        toast("Returning to TikTok Inbox to find $targetName…")
        if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
            fail("Android wouldn't perform Back before opening TikTok Inbox")
            return
        }
        handler.postDelayed({ openInbox() }, 850L)
    }

    private fun launchTikTokForNavigation() {
        val launchIntent = packageManager.getLaunchIntentForPackage(TIKTOK_PACKAGE)
        if (launchIntent == null) {
            fail("TikTok isn't installed or Android couldn't find its launch screen")
            return
        }
        toast("Opening TikTok for $targetName…")
        coldLaunchPending = true
        coldLaunchHandoffStarted = false
        try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(launchIntent)
            waitForTikTokReady(0)
        } catch (_: Exception) {
            fail("Android wouldn't launch TikTok. Try opening it once, then tap the thumbnail again.")
        }
    }

    private fun waitForTikTokReady(attempt: Int) {
        if (step != Step.OPEN_INBOX || coldLaunchHandoffStarted) return
        if (isTikTokForeground()) {
            // Start the existing Inbox flow as soon as TikTok is foreground.
            // openInbox(allowLoadWait = true) handles its own UI readiness retries.
            handler.postDelayed({
                if (step == Step.OPEN_INBOX && !coldLaunchHandoffStarted && isTikTokForeground()) {
                    continueColdLaunchIntoInbox()
                } else if (step == Step.OPEN_INBOX && !coldLaunchHandoffStarted) {
                    waitForTikTokReady(attempt + 1)
                }
            }, 350L)
            return
        }
        if (attempt >= 100) {
            fail("TikTok didn't become ready. Please try the thumbnail again.")
            return
        }
        handler.postDelayed({ waitForTikTokReady(attempt + 1) }, 250L)
    }

    private fun hasInboxEntryPoint(root: AccessibilityNodeInfo): Boolean =
        findNodes(root) { nodeText(it).equals("Inbox", ignoreCase = true) }.isNotEmpty()

    /**
     * Hand the first thumbnail tap directly into Inbox navigation once TikTok
     * reports its first foreground window. Accessibility window events can
     * arrive before rootInActiveWindow is populated, so openInbox owns the
     * short readiness retries instead of requiring another user tap.
     */
    private fun continueColdLaunchIntoInbox() {
        if (!coldLaunchPending || coldLaunchHandoffStarted || step != Step.OPEN_INBOX) return
        coldLaunchHandoffStarted = true
        coldLaunchPending = false
        toast("TikTok opened; continuing the selected stream automatically…")
        handler.postDelayed({ openInbox(allowLoadWait = true) }, 650L)
    }

    private fun beginSearchNavigation(alreadyBackedOut: Boolean = false) {
        step = Step.OPEN_INBOX
        toast("No saved TikTok username for $targetName; using TikTok search")
        if (alreadyBackedOut) {
            handler.postDelayed({ openInbox() }, 650L)
            return
        }
        val backed = performGlobalAction(GLOBAL_ACTION_BACK)
        if (!backed) {
            fail("Android wouldn't perform Back before TikTok search")
            return
        }
        handler.postDelayed({ openInbox() }, 850L)
    }

    private fun openSavedLive(handle: String) {
        if (!isTikTokForeground()) {
            fail("TikTok isn't in the foreground. Open TikTok and try again.")
            return
        }

        // TikTok often rejects a LIVE deep link while another LIVE room is
        // still active. Leave the current room first, then open the target.
        if (isInsideTikTokLive()) {
            toast("Leaving the current LIVE before switching to $targetName…")
            if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
                fail("Android couldn't leave the current LIVE before switching")
                return
            }
            handler.postDelayed({ launchSavedLive(handle) }, 750L)
        } else {
            launchSavedLive(handle)
        }
    }

    private fun launchSavedLive(handle: String) {
        if (!isTikTokForeground()) {
            fail("TikTok isn't ready after leaving the previous LIVE")
            return
        }
        step = Step.OPEN_SAVED_LIVE
        toast("Opening $targetName's LIVE…")
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.tiktok.com/@$handle/live"))
                .setPackage(TIKTOK_PACKAGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            handler.postDelayed({ verifySavedLiveOrFallback(handle) }, 2200L)
        } catch (_: Exception) {
            toast("Saved LIVE link couldn't open; falling back to TikTok search")
            beginSearchNavigation(alreadyBackedOut = true)
        }
    }

    private fun isInsideTikTokLive(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != TIKTOK_PACKAGE) return false
        val labels = findNodes(root) { true }.map { nodeText(it).lowercase() }
        val allText = labels.joinToString(" ")
        val roomSignals = listOf("comment", "gift", "share", "send", "viewer")
            .count { signal -> allText.contains(signal) }
        return roomSignals >= 2
    }

    private fun verifySavedLiveOrFallback(handle: String) {
        if (step != Step.OPEN_SAVED_LIVE) return
        val root = rootInActiveWindow
        val labels = if (root == null) emptyList() else findNodes(root) { true }.map { nodeText(it).lowercase() }
        val allText = labels.joinToString(" ")
        val wanted = normalize(targetName)
        val nameVisible = labels.any { normalize(it.removePrefix("@")).contains(wanted) } ||
            labels.any { normalize(it.removePrefix("@")) == normalize(handle) }
        val roomSignals = listOf("comment", "gift", "share", "send", "viewer")
            .count { signal -> allText.contains(signal) }
        if (isTikTokForeground() && nameVisible && roomSignals >= 2) {
            step = Step.IDLE
            toast("You're in $targetName's LIVE. Timers are still running.")
        } else {
            toast("Saved link didn't verify as the correct LIVE; trying TikTok search")
            beginSearchNavigation(alreadyBackedOut = true)
        }
    }

    private fun identityPreferenceKey(name: String): String =
        "stream_identity_" + normalize(name)

    private fun retryVisibleIdentityCapture() {
        if (pendingIdentityName.isNotBlank() &&
            android.os.SystemClock.elapsedRealtime() <= pendingIdentityUntil) {
            handler.postDelayed({ captureVisibleIdentity() }, 400L)
        }
    }

    private fun captureVisibleIdentity() {
        if (pendingIdentityName.isBlank() ||
            android.os.SystemClock.elapsedRealtime() > pendingIdentityUntil) {
            pendingIdentityName = ""
            return
        }
        if (!isTikTokForeground()) {
            retryVisibleIdentityCapture()
            return
        }
        val root = rootInActiveWindow ?: run {
            retryVisibleIdentityCapture()
            return
        }
        val screen = Rect()
        root.getBoundsInScreen(screen)
        val target = normalize(pendingIdentityName)
        val visibleName = findNodes(root) { node ->
            val text = nodeText(node)
            if (text.isBlank() || normalize(text).length < 4) false else {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                bounds.top <= screen.top + (screen.height() * 0.38f).toInt() &&
                    (normalize(text).contains(target) || target.contains(normalize(text)))
            }
        }.isNotEmpty()
        if (!visibleName) {
            retryVisibleIdentityCapture()
            return
        }
        val handles = findNodes(root) { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val text = nodeText(node)
            bounds.top >= screen.top && bounds.top <= screen.top + (screen.height() * 0.30f).toInt() &&
                Regex("@([A-Za-z0-9._]{2,24})").containsMatchIn(text)
        }.mapNotNull { node ->
            Regex("@([A-Za-z0-9._]{2,24})").find(nodeText(node))?.groupValues?.getOrNull(1)
        }.distinct()
        if (handles.size == 1) {
            getSharedPreferences("overlay_settings", Context.MODE_PRIVATE).edit()
                .putString(identityPreferenceKey(pendingIdentityName), handles.first())
                .apply()
            toast("Saved TikTok account identity for $pendingIdentityName")
            pendingIdentityName = ""
        } else {
            // Accessibility may publish the creator handle a moment after the
            // stream row is detected. Retry briefly instead of silently losing it.
            retryVisibleIdentityCapture()
        }
    }

    private fun openInbox(allowLoadWait: Boolean = false, attempt: Int = 0) {
        if (!isTikTokForeground()) {
            if (allowLoadWait && attempt < 35) {
                handler.postDelayed({ openInbox(allowLoadWait, attempt + 1) }, 400L)
            } else {
                fail("TikTok isn't in the foreground. Open TikTok and try again.")
            }
            return
        }
        val root = rootInActiveWindow
        if (root == null) {
            if (allowLoadWait && attempt < 35) {
                handler.postDelayed({ openInbox(allowLoadWait, attempt + 1) }, 400L)
            } else {
                fail("Couldn't read TikTok's screen")
            }
            return
        }
        toast("Step 2/5: TikTok is open; checking for Inbox")
        val inboxNodes = findNodes(root) { node ->
            nodeText(node).equals("Inbox", ignoreCase = true)
        }
        val inboxButton = inboxNodes.firstOrNull { it.isClickable }
        if (inboxButton != null) {
            toast("Step 3/5: Inbox control found; opening it")
            if (!clickNodeOrParent(inboxButton)) {
                fail("Step 3 failed: found Inbox but couldn't tap it")
                return
            }
            handler.postDelayed({ checkVisibleTargetBeforeRefresh() }, 550L)
        } else if (inboxNodes.isNotEmpty()) {
            toast("Inbox is already selected; checking visible LIVE streams before refreshing")
            handler.postDelayed({ checkVisibleTargetBeforeRefresh() }, 350L)
        } else if (allowLoadWait && attempt < 60) {
            // Keep waiting through TikTok's startup frames until Inbox is exposed.
            handler.postDelayed({ openInbox(allowLoadWait, attempt + 1) }, 400L)
        } else {
            fail("Couldn't find TikTok's Inbox page")
        }
    }

    /**
     * Check the currently visible Inbox carousel before refreshing. If the requested
     * creator is already on screen, select it immediately instead of disturbing
     * the carousel with an unnecessary pull-to-refresh.
     */
    private fun checkVisibleTargetBeforeRefresh(attempt: Int = 0) {
        if (step != Step.OPEN_INBOX) return
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground before checking visible LIVE streams")
            return
        }
        val root = rootInActiveWindow
        if (root == null) {
            if (attempt < 8) {
                handler.postDelayed({ checkVisibleTargetBeforeRefresh(attempt + 1) }, 150L)
            } else {
                fail("Couldn't read the Inbox before checking for $targetName")
            }
            return
        }
        if (!hasCarouselTarget()) {
            fail("Set Settings > Targeting > Carousel Swipe Location before navigating")
            return
        }
        recordCarouselDiagnosticSnapshot(root)
        val match = findInboxNameBounds(root)
        if (match != null) {
            toast("$targetName is already visible; confirming and opening it now…")
            tapCarouselName(match, 0)
            return
        }
        toast("$targetName isn't visible yet; refreshing Inbox before the carousel search…")
        handler.postDelayed({ startInboxRefresh() }, 100L)
    }

    /**
     * Pull down from the physical center of the display to refresh TikTok Inbox.
     * Wait for an exposed refresh/progress indicator to appear and disappear.
     * If TikTok does not expose one to Accessibility, use the existing Wait Time
     * setting as a fallback rather than blocking navigation indefinitely.
     */
    private fun startInboxRefresh() {
        if (step != Step.OPEN_INBOX) return
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground before Inbox refresh")
            return
        }

        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(metrics)
        val startX = metrics.widthPixels / 2
        val startY = metrics.heightPixels / 2
        val endY = (startY + (metrics.heightPixels * 0.28f).toInt())
            .coerceAtMost(metrics.heightPixels - 1)
        if (endY <= startY + 80) {
            fail("Couldn't calculate a safe center-screen Inbox refresh gesture")
            return
        }

        refreshObservationActive = true
        refreshIndicatorSeen = false
        refreshGestureCompleted = false
        refreshStartedAt = android.os.SystemClock.elapsedRealtime()

        val pullPath = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(startX.toFloat(), endY.toFloat())
        }
        val pullStroke = GestureDescription.StrokeDescription(pullPath, 0L, 450L)
        val pullGesture = GestureDescription.Builder().addStroke(pullStroke).build()
        toast("Pulling down from screen center to refresh TikTok Inbox…")
        val accepted = dispatchGesture(pullGesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                refreshGestureCompleted = true
                handler.postDelayed({ pollInboxRefreshCompletion() }, 100L)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                refreshObservationActive = false
                fail("Android cancelled the Inbox pull-to-refresh gesture")
            }
        }, handler)
        if (!accepted) {
            refreshObservationActive = false
            fail("Android rejected the Inbox pull-to-refresh gesture")
        }
    }

    private fun pollInboxRefreshCompletion() {
        if (!refreshObservationActive || !refreshGestureCompleted || step != Step.OPEN_INBOX) return

        val root = rootInActiveWindow
        if (root != null && root.packageName?.toString() != TIKTOK_PACKAGE) {
            refreshObservationActive = false
            fail("TikTok left the foreground while refreshing Inbox")
            return
        }

        val indicatorVisible = root?.let { isRefreshIndicatorVisible(it) } ?: false
        if (indicatorVisible && !refreshIndicatorSeen) {
            refreshIndicatorSeen = true
            toast("TikTok refresh detected; waiting for it to finish…")
        }

        val elapsed = android.os.SystemClock.elapsedRealtime() - refreshStartedAt
        if (refreshIndicatorSeen && !indicatorVisible) {
            refreshObservationActive = false
            toast("Inbox refresh completed; scanning the LIVE carousel…")
            scanInboxStreamList(0)
            return
        }

        val fallbackMs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .getInt("automation_wait_time_seconds", 3).coerceIn(1, 5) * 1000L
        if (!refreshIndicatorSeen && elapsed >= fallbackMs) {
            refreshObservationActive = false
            toast("Refresh indicator unavailable; continuing after fallback wait…")
            scanInboxStreamList(0)
            return
        }

        if (refreshIndicatorSeen && elapsed >= 8000L) {
            refreshObservationActive = false
            fail("TikTok's refresh indicator did not clear; stopped before scanning a possibly refreshing carousel")
            return
        }

        handler.postDelayed({ pollInboxRefreshCompletion() }, 100L)
    }

    private fun isRefreshIndicatorVisible(root: AccessibilityNodeInfo): Boolean {
        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return false
        return findNodes(root) { node ->
            if (!node.isVisibleToUser) {
                false
            } else {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val className = node.className?.toString()?.lowercase().orEmpty()
                val viewId = node.viewIdResourceName?.lowercase().orEmpty()
                val label = nodeText(node).lowercase()
                val progressLike = className.contains("progressbar") ||
                    className.contains("progressindicator") ||
                    className.contains("spinner") ||
                    viewId.contains("refresh") ||
                    viewId.contains("progress") ||
                    viewId.contains("loading") ||
                    label.contains("refreshing") ||
                    label.contains("loading")
                val nearRefreshArea = bounds.centerY() <= screen.top + (screen.height() * 0.55f).toInt() &&
                    kotlin.math.abs(bounds.centerX() - screen.centerX()) <= (screen.width() * 0.40f).toInt()
                progressLike && bounds.width() > 0 && bounds.height() > 0 && nearRefreshArea
            }
        }.isNotEmpty()
    }

    /**
     * Experimental route: use TikTok\'s visible Inbox LIVE list rather than
     * search/deep links. A candidate must match the requested creator name
     * and have an image/thumbnail node in the same row before it can be tapped.
     */
    private fun scanInboxStreamList(attempt: Int, settleRetry: Int = 0) {
        if (step != Step.OPEN_INBOX) return
        if (!isTikTokForeground()) { fail("TikTok left the foreground while opening Inbox"); return }
        val root = rootInActiveWindow ?: run { fail("Couldn't read TikTok's Inbox LIVE carousel"); return }
        if (!hasCarouselTarget()) { fail("Set Settings > Targeting > Carousel Swipe Location before navigating"); return }
        val match = findInboxNameBounds(root)
        if (match != null) {
            toast("Found creator name $targetName; tapping the text…")
            tapCarouselName(match, 0)
            return
        }
        // TikTok sometimes updates the carousel's Accessibility tree a beat
        // after the visual swipe settles. Re-read fresh trees before deciding
        // the item was missed; this does not loosen exact-name matching.
        if (settleRetry < 2) {
            handler.postDelayed({
                if (step == Step.OPEN_INBOX) scanInboxStreamList(attempt, settleRetry + 1)
            }, 180L)
            return
        }
        if (attempt >= 30) {
            failWithCarouselDiagnostics("Stopped after 30 carousel checks without finding $targetName.")
            return
        }
        val beforeSwipe = carouselVisibleNameSignature(root)
        softScanCandidateFound = false
        toast("Stream not visible; soft-scanning during swipe (" + (attempt + 1) + "/30)…")
        swipeInboxCarouselLeft {
            if (step != Step.OPEN_INBOX) return@swipeInboxCarouselLeft
            if (softScanCandidateFound) {
                // Never use coordinates captured while the carousel was moving.
                // Re-enter the normal scan path so it reads a fresh tree and
                // performs the unchanged exact-name verification before tapping.
                softScanCandidateFound = false
                handler.postDelayed({
                    if (step == Step.OPEN_INBOX) scanInboxStreamList(attempt)
                }, 120L)
            } else {
                handler.postDelayed({
                    if (step != Step.OPEN_INBOX) return@postDelayed
                    val afterRoot = rootInActiveWindow
                    val afterSwipe = if (afterRoot == null) "" else carouselVisibleNameSignature(afterRoot)
                    if (afterRoot != null) recordCarouselDiagnosticSnapshot(afterRoot)
                    if (beforeSwipe.isNotBlank() && afterSwipe == beforeSwipe) {
                        failWithCarouselDiagnostics("Reached the end of the LIVE carousel. $targetName wasn't found.")
                    } else {
                        scanInboxStreamList(attempt + 1)
                    }
                }, 450L)
            }
        }
    }

    private fun recordCarouselDiagnosticSnapshot(root: AccessibilityNodeInfo) {
        captureCarouselVisualSnapshot(root)
        if (carouselDiagnosticLines.size >= 100) return
        val target = carouselTargetRect(root) ?: return
        findNodes(root) { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            Rect.intersects(bounds, target) && bounds.width() > 0 && bounds.height() > 0 &&
                (!node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank() ||
                    !node.hintText.isNullOrBlank())
        }.forEach { node ->
            if (carouselDiagnosticLines.size >= 100) return@forEach
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            fun clean(value: CharSequence?): String =
                value?.toString()?.replace(Regex("\\s+"), " ")?.trim()?.take(100).orEmpty()
            val fields = listOf(
                "text=${clean(node.text)}",
                "desc=${clean(node.contentDescription)}",
                "hint=${clean(node.hintText)}"
            ).filterNot { it.endsWith("=") }
            if (fields.isNotEmpty()) {
                carouselDiagnosticLines.add(
                    "bounds=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}" +
                        " class=${node.className} clickable=${node.isClickable} " + fields.joinToString(" | ")
                )
            }
        }
    }

    private fun failWithCarouselDiagnostics(message: String) {
        // Let asynchronous screenshot/OCR callbacks finish before composing the report.
        softScanPollingActive = false
        handler.removeCallbacks(softScanPollRunnable)
        handler.postDelayed({
            val report = buildString {
                append("Givvy Goblin carousel visual + accessibility diagnostic\\n")
                append("Requested stream: ").append(targetName).append("\\n")
                append("Accessibility nodes captured in carousel area: ")
                    .append(carouselDiagnosticLines.size).append("\\n")
                carouselDiagnosticLines.forEach { append(it).append("\\n") }
                append("\\nVisual screenshot frames attempted: ").append(carouselVisualCaptureAttempts)
                append("\\nCarousel screenshots saved: ").append(carouselVisualSavedCount)
                append("\\nScreenshots location: Pictures/GivvyGoblin Diagnostic (if saved)")
                append("\\nVisual OCR lines captured: ").append(carouselVisualLines.size).append("\\n")
                carouselVisualLines.forEach { append(it).append("\\n") }
                if (carouselVisualErrors.isNotEmpty()) {
                    append("\\nVisual capture errors:\\n")
                    carouselVisualErrors.forEach { append(it).append("\\n") }
                }
            }
            runCatching {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Givvy Goblin carousel visual diagnostic", report))
            }
            fail("$message Visual/OCR diagnostic copied to clipboard. Paste it here; also attach the saved carousel screenshots if available.")
        }, 1800L)
    }

    @android.annotation.TargetApi(30)
    private fun captureCarouselVisualSnapshot(root: AccessibilityNodeInfo) {
        if (android.os.Build.VERSION.SDK_INT < 30 || carouselVisualCaptureAttempts >= 12) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastCarouselVisualCaptureAt < 900L) return
        val target = carouselTargetRect(root) ?: return
        if (target.width() < 20 || target.height() < 20) return
        lastCarouselVisualCaptureAt = now
        val frameNumber = ++carouselVisualCaptureAttempts
        val callbackExecutor = Executor { command ->
            if (!handler.post(command)) command.run()
        }
        takeScreenshot(Display.DEFAULT_DISPLAY, callbackExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                val hardwareBuffer = screenshot.hardwareBuffer
                val hardwareBitmap = try {
                    Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                } catch (_: Exception) {
                    null
                } finally {
                    hardwareBuffer.close()
                }
                if (hardwareBitmap == null) {
                    carouselVisualErrors.add("Frame $frameNumber: Android returned no screenshot bitmap")
                    return
                }
                val fullBitmap = try {
                    hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                } catch (_: Exception) {
                    null
                } finally {
                    hardwareBitmap.recycle()
                }
                if (fullBitmap == null) {
                    carouselVisualErrors.add("Frame $frameNumber: screenshot bitmap conversion failed")
                    return
                }
                val cropBounds = Rect(target)
                if (!cropBounds.intersect(0, 0, fullBitmap.width, fullBitmap.height) ||
                    cropBounds.width() < 20 || cropBounds.height() < 20) {
                    fullBitmap.recycle()
                    carouselVisualErrors.add("Frame $frameNumber: carousel crop was outside screenshot bounds")
                    return
                }
                val crop = try {
                    Bitmap.createBitmap(fullBitmap, cropBounds.left, cropBounds.top,
                        cropBounds.width(), cropBounds.height())
                } catch (_: Exception) {
                    null
                }
                fullBitmap.recycle()
                if (crop == null) {
                    carouselVisualErrors.add("Frame $frameNumber: couldn't crop the carousel screenshot")
                    return
                }
                saveCarouselDiagnosticImage(crop, frameNumber)
                carouselVisualRecognizer.process(InputImage.fromBitmap(crop, 0))
                    .addOnSuccessListener { result ->
                        val lines = result.textBlocks.flatMap { it.lines }
                        if (lines.isEmpty()) {
                            carouselVisualLines.add("frame=$frameNumber no OCR text detected")
                        } else {
                            lines.forEach { line ->
                                val box = line.boundingBox
                                val boundsText = if (box == null) "bounds=unknown" else
                                    "bounds=${box.left + cropBounds.left},${box.top + cropBounds.top}," +
                                    "${box.right + cropBounds.left},${box.bottom + cropBounds.top}"
                                val cleaned = line.text.replace(Regex("\\s+"), " ").trim().take(120)
                                if (cleaned.isNotBlank()) {
                                    carouselVisualLines.add("frame=$frameNumber $boundsText text=$cleaned")
                                }
                            }
                        }
                    }
                    .addOnFailureListener { error ->
                        carouselVisualErrors.add("Frame $frameNumber OCR failed: ${error.javaClass.simpleName}")
                    }
                    .addOnCompleteListener { crop.recycle() }
            }

            override fun onFailure(errorCode: Int) {
                carouselVisualErrors.add("Frame $frameNumber screenshot failed with Android error $errorCode")
            }
        })
    }

    private fun saveCarouselDiagnosticImage(bitmap: Bitmap, frameNumber: Int) {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            carouselVisualErrors.add("Frame $frameNumber: Gallery saving requires Android 10 or newer")
            return
        }
        var imageUri: android.net.Uri? = null
        try {
            val stamp = android.text.format.DateFormat.format("yyyyMMdd_HHmmss", java.util.Date()).toString()
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "GivvyGoblin_Carousel_${stamp}_${frameNumber}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/GivvyGoblin Diagnostic")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            imageUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Gallery refused the screenshot")
            contentResolver.openOutputStream(imageUri!!)?.use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)) {
                    throw IllegalStateException("JPEG encoding failed")
                }
            } ?: throw IllegalStateException("Couldn't open the Gallery image stream")
            contentResolver.update(imageUri!!, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null)
            carouselVisualSavedCount++
        } catch (error: Exception) {
            imageUri?.let { runCatching { contentResolver.delete(it, null, null) } }
            carouselVisualErrors.add("Frame $frameNumber image save failed: ${error.javaClass.simpleName}")
        }
    }

    private fun carouselVisibleNameSignature(root: AccessibilityNodeInfo): String {
        val target = carouselTargetRect(root) ?: return ""
        return findNodes(root) { node ->
            val label = nodeText(node)
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            label.length >= 3 && Rect.intersects(bounds, target)
        }.map { normalize(nodeText(it)) }.filter { it.length >= 3 }.distinct().sorted().joinToString("|")
    }

    /**
     * Swipe left across the top LIVE carousel (the red-circled strip in the
     * user's screenshot). This reveals additional stream cards from the right.
     */
    private fun swipeInboxCarouselLeft(onComplete: () -> Unit) {
        val root = rootInActiveWindow ?: run {
            fail("Inbox disappeared before scrolling the LIVE carousel")
            return
        }
        val target = carouselTargetRect(root) ?: run {
            fail("Carousel target is not set")
            return
        }
        if (target.width() < 80 || target.height() < 30) {
            fail("Carousel target is too small or outside the visible screen; reopen Targeting and adjust it")
            return
        }

        val y = target.centerY()
        val automationPrefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
        val speedMs = automationPrefs.getInt("automation_swipe_speed_ms", 170).coerceIn(70, 270).toLong()
        val distanceScale = automationPrefs.getInt("automation_swipe_distance_percent", 75).coerceIn(45, 105) / 100f
        // 100% exactly preserves the proven 60.48%-of-target-width swipe.
        // The slider scales the travel symmetrically around the target center.
        val halfTravel = 0.3024f * distanceScale
        val startX = target.left + (target.width() * (0.5f + halfTravel)).toInt()
        val endX = target.left + (target.width() * (0.5f - halfTravel)).toInt()
        val holdStart = startX.toFloat()
        val holdPath = Path().apply {
            moveTo(holdStart, y.toFloat())
            lineTo(holdStart + 2f, y.toFloat())
        }
        val holdStroke = GestureDescription.StrokeDescription(holdPath, 0L, 300L, true)

        // Android requires the continuing stroke to be dispatched in a second
        // gesture. The drag is split into short continuations so a soft-scan hit
        // can stop further travel instead of waiting for the full swipe to finish.
        val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
        toast("Swipe test: holding at carousel target…")
        val accepted = dispatchGesture(holdGesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                softScanPollingActive = true
                softScanCandidateFound = false
                handler.removeCallbacks(softScanPollRunnable)
                handler.postDelayed(softScanPollRunnable, 0L)
                toast("Swipe test: scrolling in short segments with continuous soft scan…")

                val dragStartX = holdStart + 2f
                val totalDelta = endX.toFloat() - dragStartX
                val segmentCount = ((speedMs + 44L) / 45L).toInt().coerceAtLeast(1)
                val segmentDuration = (speedMs / segmentCount).coerceAtLeast(20L)
                var dispatchNextSegment: (
                    GestureDescription.StrokeDescription, Float, Int
                ) -> Unit = { _, _, _ -> }

                fun stopSoftScan() {
                    softScanPollingActive = false
                    handler.removeCallbacks(softScanPollRunnable)
                }

                dispatchNextSegment = { previousStroke, fromX, completedSegments ->
                    if (step != Step.OPEN_INBOX) {
                        stopSoftScan()
                    } else if (softScanCandidateFound) {
                        // The current segment has completed. Release the continuing
                        // touch with only a tiny forward movement, then immediately
                        // re-read the settled Accessibility tree before any tap.
                        val releaseX = fromX + if (endX.toFloat() < fromX) -2f else 2f
                        val releasePath = Path().apply {
                            moveTo(fromX, y.toFloat())
                            lineTo(releaseX, y.toFloat())
                        }
                        val releaseStroke = previousStroke.continueStroke(releasePath, 0L, 20L, false)
                        val releaseGesture = GestureDescription.Builder().addStroke(releaseStroke).build()
                        val released = dispatchGesture(releaseGesture, object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                stopSoftScan()
                                toast("Target spotted mid-scroll; stopping to confirm $targetName…")
                                handler.postDelayed(onComplete, 90L)
                            }
                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                stopSoftScan()
                                fail("Android cancelled the scroll stop after spotting $targetName")
                            }
                        }, handler)
                        if (!released) {
                            stopSoftScan()
                            fail("Android couldn't stop the carousel after spotting $targetName")
                        }
                    } else {
                        val nextIndex = completedSegments + 1
                        val nextX = if (nextIndex >= segmentCount) {
                            endX.toFloat()
                        } else {
                            dragStartX + totalDelta * nextIndex / segmentCount
                        }
                        val willContinue = nextIndex < segmentCount
                        val segmentPath = Path().apply {
                            moveTo(fromX, y.toFloat())
                            lineTo(nextX, y.toFloat())
                        }
                        val segmentStroke = previousStroke.continueStroke(
                            segmentPath, 0L, segmentDuration, willContinue
                        )
                        val segmentGesture = GestureDescription.Builder().addStroke(segmentStroke).build()
                        val segmentAccepted = dispatchGesture(segmentGesture, object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (softScanCandidateFound && !willContinue) {
                                    stopSoftScan()
                                    toast("Target spotted as scrolling finished; confirming $targetName…")
                                    handler.postDelayed(onComplete, 90L)
                                } else if (willContinue) {
                                    dispatchNextSegment(segmentStroke, nextX, nextIndex)
                                } else {
                                    stopSoftScan()
                                    toast("Swipe test: Android completed the left drag")
                                    handler.postDelayed(onComplete, 950L)
                                }
                            }
                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                stopSoftScan()
                                fail("Android cancelled a carousel drag segment")
                            }
                        }, handler)
                        if (!segmentAccepted) {
                            stopSoftScan()
                            fail("Android rejected a carousel drag segment")
                        }
                    }
                }

                dispatchNextSegment(holdStroke, dragStartX, 0)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                fail("Android cancelled the initial carousel touch/hold")
            }
        }, handler)
        if (!accepted) {
            fail("Android rejected the initial carousel touch/hold. Check the Targeting box and Accessibility gesture permission.")
        }
    }

    /**
     * Match the exact creator label shown below a circular LIVE thumbnail.
     * TikTok exposes both elements in the same carousel target region. Pair
     * the label with the closest image directly above it, then tap the image
     * center by screen coordinates (never a broad parent/card click).
     */
    /**
     * Find the exact creator-name text inside the carousel target region.
     * For this test, do not require or inspect thumbnail/image accessibility nodes.
     * Tap the center of the matching text bounds directly.
     */
    private fun findInboxNameBounds(root: AccessibilityNodeInfo): Rect? {
        val wanted = normalize(targetName.removePrefix("@"))
        if (wanted.length < 3) return null
        val target = carouselTargetRect(root) ?: return null
        val matches = findNodes(root) { node ->
            val label = normalize(nodeText(node).removePrefix("@"))
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            label == wanted && bounds.width() > 0 && bounds.height() > 0 &&
                Rect.intersects(bounds, target)
        }
        return matches.mapNotNull { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            bounds.takeIf { it.width() > 0 && it.height() > 0 }
        }.minByOrNull { bounds ->
            // Prefer the most central exact-name label if TikTok exposes duplicates.
            kotlin.math.abs(bounds.centerX() - target.centerX()) +
                kotlin.math.abs(bounds.centerY() - target.centerY())
        }
    }

    /**
     * Tap only a freshly matched exact creator label. After the first tap,
     * verify the destination; if the same label is still visible, retry once.
     * If the screen is transitioning, allow one extra verification window
     * before giving up. This avoids blind repeated taps or broad card clicks.
     */
    private fun tapCarouselName(bounds: Rect, retry: Int) {
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground before opening $targetName")
            return
        }
        step = Step.VERIFY_LIVE
        if (!tapScreenPoint(bounds.centerX(), bounds.centerY())) {
            if (retry == 0) {
                handler.postDelayed({
                    val freshRoot = rootInActiveWindow
                    val freshMatch = if (freshRoot != null && isTikTokForeground())
                        findInboxNameBounds(freshRoot) else null
                    if (freshMatch != null) tapCarouselName(freshMatch, 1)
                    else fail("Found $targetName, but Android rejected the text tap")
                }, 250L)
            } else {
                fail("Found $targetName, but Android rejected the retry tap")
            }
            return
        }
        handler.postDelayed({ verifyCarouselTap(retry) }, 1800L)
    }

    private fun verifyCarouselTap(retry: Int) {
        if (step != Step.VERIFY_LIVE) return
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground; couldn't confirm $targetName opened")
            return
        }
        val root = rootInActiveWindow
        if (root != null) {
            val labels = findNodes(root) { true }.map { nodeText(it).lowercase() }
            val allText = labels.joinToString(" ")
            val wanted = normalize(targetName)
            val nameVisible = labels.any { normalize(it.removePrefix("@")).contains(wanted) }
            val liveSignals = listOf("comment", "gift", "share", "send", "viewer")
                .count { signal -> allText.contains(signal) }
            if (nameVisible && liveSignals >= 2) {
                step = Step.IDLE
                toast("You're in $targetName's LIVE. Givvy Goblin timers are still running.")
                return
            }
            if (retry == 0) {
                val stillOnCarousel = findInboxNameBounds(root)
                if (stillOnCarousel != null) {
                    toast("Tap didn't open $targetName yet; retrying the exact text once…")
                    handler.postDelayed({ tapCarouselName(stillOnCarousel, 1) }, 250L)
                    return
                }
                // The label may disappear while TikTok is opening the room.
                // Give the transition one more short verification window.
                handler.postDelayed({ verifyCarouselTap(1) }, 800L)
                return
            }
        } else if (retry == 0) {
            handler.postDelayed({ verifyCarouselTap(1) }, 800L)
            return
        }
        fail("TikTok was opened, but I couldn't verify $targetName's LIVE. Check the screen before continuing.")
    }

    /** Dispatch a short physical tap at the center of the matched creator-name text. */
    private fun tapScreenPoint(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 75L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                toast("Creator-name text tap completed; checking that $targetName opened…")
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                fail("Android cancelled the creator-name text tap for $targetName")
            }
        }, handler)
    }

    /**
     * Use TikTok's main Inbox search bar, not the small LIVE-row search.
     */
    private fun hasCarouselTarget():Boolean =
        getSharedPreferences("overlay_settings",Context.MODE_PRIVATE).getBoolean("carousel_target_saved",false)
    private fun carouselTargetRect(root:AccessibilityNodeInfo):Rect? {
        val prefs=getSharedPreferences("overlay_settings",Context.MODE_PRIVATE)
        if(!prefs.getBoolean("carousel_target_saved",false))return null
        val rootBounds=Rect();root.getBoundsInScreen(rootBounds);val dm=resources.displayMetrics
        val l=prefs.getInt("carousel_target_left",0)/10000f;val t=prefs.getInt("carousel_target_top",0)/10000f
        val r=prefs.getInt("carousel_target_right",10000)/10000f;val b=prefs.getInt("carousel_target_bottom",10000)/10000f
        val fullW=dm.widthPixels.toFloat().coerceAtLeast(1f);val fullH=dm.heightPixels.toFloat().coerceAtLeast(1f)
        return Rect((rootBounds.left+l*fullW).toInt().coerceAtLeast(rootBounds.left),
         (rootBounds.top+t*fullH).toInt().coerceAtLeast(rootBounds.top),
         (rootBounds.left+r*fullW).toInt().coerceAtMost(rootBounds.right),
         (rootBounds.top+b*fullH).toInt().coerceAtMost(rootBounds.bottom))
    }

    private fun openInboxSearch() {
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground")
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't read the Inbox")
            return
        }
        val search = findNodes(root) { node ->
            node.isClickable && isSearchLabel(node)
        }.minByOrNull { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            bounds.top.toLong() * bounds.top.toLong() +
                bounds.left.toLong() * bounds.left.toLong()
        }
        if (search == null) {
            if (findNodes(root) { it.isEditable }.isEmpty()) {
                fail("Couldn't find TikTok's main Inbox search bar")
                return
            }
            step = Step.ENTER_QUERY
            handler.postDelayed({ enterSearchQuery() }, 250L)
            return
        }
        if (!clickNodeOrParent(search)) {
            fail("Found Inbox search, but couldn't tap it")
            return
        }
        toast("Inbox search opened")
        step = Step.ENTER_QUERY
        handler.postDelayed({ enterSearchQuery() }, 650L)
    }

    private fun isSearchLabel(node: AccessibilityNodeInfo): Boolean {
        val labels = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString(),
            node.hintText?.toString()
        ).joinToString(" ").lowercase()
        return labels.contains("search")
    }

    private fun enterSearchQuery() {
        val root = rootInActiveWindow ?: run {
            fail("TikTok Inbox search didn't open")
            return
        }
        val field = findNodes(root) { node ->
            node.isEditable || node.className?.toString()?.contains("EditText", true) == true
        }.firstOrNull()
        if (field == null) {
            fail("Couldn't find the Inbox search field")
            return
        }
        toast("Inbox search field found; entering creator name")
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            // Trailing ellipsis was removed before searching; use the visible letters only.
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetName)
        }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            fail("TikTok wouldn't accept the full channel name")
            return
        }
        toast("Creator name entered; checking matching results")
        step = Step.SELECT_RESULT
        handler.postDelayed({ selectExactResult() }, 1100L)
    }

    private fun selectExactResult() {
        val root = rootInActiveWindow ?: run {
            fail("No search results appeared")
            return
        }
        val wanted = normalize(targetName)
        val matches = findNodes(root) { node ->
            !node.isEditable &&
                node.className?.toString()?.contains("EditText", true) != true &&
                normalize(nodeText(node)).startsWith(wanted) && nodeText(node).isNotBlank()
        }
        if (matches.isEmpty()) {
            fail("No creator result begins with $targetName")
            return
        }
        // Do not risk opening the wrong account if the truncated prefix is ambiguous.
        val distinctNames = matches.map { normalize(nodeText(it)) }.distinct()
        if (distinctNames.size > 1) {
            fail("More than one creator starts with $targetName; refusing to open the wrong account")
            return
        }
        val selected = matches.firstOrNull { clickNodeOrParent(it) }
        if (selected == null) {
            fail("Found $targetName, but couldn't open it")
            return
        }
        step = Step.OPEN_CREATOR_PROFILE
        toast("Creator result opened; opening profile from chat header…")
        handler.postDelayed({ openCreatorProfileFromChat() }, 900L)
    }

    /**
     * Inbox search results open a DM thread. The creator identity at the top
     * of that thread is the safe route to the creator profile.
     */
    private fun openCreatorProfileFromChat() {
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground before the creator profile opened")
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't read the creator conversation")
            return
        }
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        val headerBottom = rootBounds.top + (rootBounds.height() * 0.22f).toInt()
        val headerMatches = findNodes(root) { node ->
            val label = nodeText(node)
            if (label.isBlank() || !normalize(label).startsWith(normalize(targetName))) {
                false
            } else {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                bounds.top >= rootBounds.top && bounds.top <= headerBottom
            }
        }
        if (headerMatches.isEmpty()) {
            fail("Opened the chat, but couldn't find $targetName in its top header")
            return
        }
        val opened = headerMatches.any { clickHeaderNode(it) }
        if (!opened) {
            fail("Found $targetName in the chat header, but couldn't open the profile")
            return
        }
        toast("Creator header opened; selecting the large profile thumbnail…")
        handler.postDelayed({ openProfileFromPreview() }, 850L)
    }

    /**
     * TikTok may show an intermediate creator preview after the chat header.
     * Its large avatar/thumbnail is positioned on the right; tap that image's
     * clickable container to finish opening the actual profile.
     */
    private fun openProfileFromPreview() {
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground before the profile preview opened")
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't read the creator preview")
            return
        }
        val screen = Rect()
        root.getBoundsInScreen(screen)
        val rightStart = screen.left + (screen.width() * 0.48f).toInt()
        val candidates = findNodes(root) { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val label = listOfNotNull(
                node.contentDescription?.toString(),
                node.text?.toString()
            ).joinToString(" ").lowercase()
            val imageNode = node.className?.toString()?.contains("Image", true) == true
            val avatarLabel = label.contains("profile") || label.contains("avatar") ||
                label.contains("photo") || label.contains("picture")
            bounds.centerX() >= rightStart &&
                bounds.width() > 0 && bounds.height() > 0 &&
                (imageNode || avatarLabel)
        }
        // Prefer a clearly identified profile/avatar image, then the largest
        // image on the right side of the preview.
        val selected = candidates.sortedWith(
            compareBy<AccessibilityNodeInfo> {
                val label = listOfNotNull(
                    it.contentDescription?.toString(), it.text?.toString()
                ).joinToString(" ").lowercase()
                if (label.contains("profile") || label.contains("avatar") ||
                    label.contains("photo") || label.contains("picture")) 0 else 1
            }.thenByDescending {
                val bounds = Rect()
                it.getBoundsInScreen(bounds)
                bounds.width().toLong() * bounds.height().toLong()
            }
        ).firstOrNull { clickHeaderNode(it) }
        if (selected == null) {
            fail("Preview opened, but couldn't identify the large creator thumbnail on the right")
            return
        }
        step = Step.OPEN_LIVE
        toast("Creator profile opened; checking for an active LIVE…")
        handler.postDelayed({ openLiveFromProfile() }, 1100L)
    }

    /**
     * Only tap an explicitly labelled LIVE control on the requested creator's
     * profile. If TikTok exposes no unambiguous LIVE control, fail closed.
     */
    private fun openLiveFromProfile() {
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground before the LIVE check")
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't read the creator profile")
            return
        }
        val screen = Rect()
        root.getBoundsInScreen(screen)
        val wanted = normalize(targetName)
        val profileNameVisible = findNodes(root) { node ->
            val label = nodeText(node)
            if (label.isBlank()) false else {
                val normalized = normalize(label.removePrefix("@"))
                normalized.startsWith(wanted) || wanted.startsWith(normalized) && normalized.length >= 5
            }
        }.any { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            bounds.top <= screen.top + (screen.height() * 0.48f).toInt()
        }
        if (!profileNameVisible) {
            fail("Couldn't verify that this is $targetName's profile; not opening a LIVE")
            return
        }

        val liveLabels = findNodes(root) { node ->
            val label = nodeText(node).lowercase()
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            (label == "live" || label.contains("watch live") ||
                label.contains("live now") || label.contains("is live")) &&
                bounds.top <= screen.top + (screen.height() * 0.62f).toInt() &&
                bounds.width() > 0 && bounds.height() > 0
        }
        val opened = liveLabels.any { clickLiveControl(it, screen) }
        if (!opened) {
            fail("$targetName's profile is open, but TikTok isn't showing a clear active LIVE button")
            return
        }
        step = Step.VERIFY_LIVE
        toast("Opening $targetName's LIVE…")
        handler.postDelayed({ verifyLiveOpened() }, 1800L)
    }

    private fun clickLiveControl(node: AccessibilityNodeInfo, screen: Rect): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(6) {
            val candidate = current ?: return false
            val bounds = Rect()
            candidate.getBoundsInScreen(bounds)
            val area = bounds.width().toLong() * bounds.height().toLong()
            val screenArea = screen.width().toLong() * screen.height().toLong()
            // Avoid clicking a broad profile container when the LIVE badge itself
            // is not exposed as a clickable control.
            if (candidate.isClickable && bounds.width() > 0 && bounds.height() > 0 &&
                area < screenArea * 0.30 &&
                candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = candidate.parent
        }
        return false
    }

    private fun verifyLiveOpened() {
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground; couldn't confirm the LIVE opened")
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't confirm that $targetName's LIVE opened")
            return
        }
        val labels = findNodes(root) { true }.map { nodeText(it).lowercase() }
        val allText = labels.joinToString(" ")
        val wanted = normalize(targetName)
        val nameVisible = labels.any { normalize(it.removePrefix("@")).contains(wanted) }
        val liveRoomSignals = listOf("comment", "gift", "share", "send", "viewer")
            .count { signal -> allText.contains(signal) }
        if (nameVisible && liveRoomSignals >= 2) {
            step = Step.IDLE
            toast("You're in $targetName's LIVE. Givvy Goblin timers are still running.")
        } else {
            fail("TikTok was opened, but I couldn't verify $targetName's LIVE. Check the screen before continuing.")
        }
    }

    private fun clickHeaderNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(5) {
            val candidate = current ?: return false
            if (candidate.isClickable &&
                candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = candidate.parent
        }
        return false
    }

    private fun isTikTokForeground(): Boolean =
        rootInActiveWindow?.packageName?.toString() == TIKTOK_PACKAGE

    private fun findNodes(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            if (predicate(node)) found.add(node)
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let(::visit)
            }
        }
        visit(root)
        return found
    }

    private fun nodeText(node: AccessibilityNodeInfo): String =
        sequenceOf(node.text, node.contentDescription, node.hintText)
            .filterNotNull()
            .firstOrNull { it.isNotBlank() }
            ?.toString()
            .orEmpty()
            .trim()

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(7) {
            val candidate = current ?: return false
            if (candidate.isClickable &&
                candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = candidate.parent
        }
        return false
    }

    private fun normalize(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }

    private fun fail(message: String) {
        step = Step.IDLE
        softScanPollingActive = false
        handler.removeCallbacks(softScanPollRunnable)
        softScanCandidateFound = false
        refreshObservationActive = false
        refreshGestureCompleted = false
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        handler.removeCallbacksAndMessages(null)
        toast(message)
    }

    private fun toast(message: String) {
        handler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && step != Step.IDLE) {
            handler.removeCallbacksAndMessages(null)
            softScanPollingActive = false
            softScanCandidateFound = false
            refreshObservationActive = false
            refreshGestureCompleted = false
            coldLaunchPending = false
            coldLaunchHandoffStarted = false
            step = Step.IDLE
            toast("Goblin sequence cancelled by Back")
            return true
        }
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        // A cold launch may publish the TikTok window event before its root is
        // readable. Start the same pending navigation from that event; openInbox
        // retries until TikTok's Accessibility tree is ready.
        if (coldLaunchPending && step == Step.OPEN_INBOX &&
            event?.packageName?.toString() == TIKTOK_PACKAGE &&
            event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Start handoff on TikTok's window event; Inbox text can appear later.
            if (isTikTokForeground()) continueColdLaunchIntoInbox()
        }
        if (refreshObservationActive && event?.packageName?.toString() == TIKTOK_PACKAGE) {
            val root = rootInActiveWindow
            if (root != null && isRefreshIndicatorVisible(root)) refreshIndicatorSeen = true
        }
        // Accessibility content-change events can expose a carousel label only briefly.
        // Check the fresh tree immediately as well as the short-interval poll; still
        // require the same exact normalized target match and never tap mid-gesture.
        if (softScanPollingActive && step == Step.OPEN_INBOX &&
            event?.packageName?.toString() == TIKTOK_PACKAGE) {
            val root = rootInActiveWindow
            if (root != null && root.packageName?.toString() == TIKTOK_PACKAGE) {
                recordCarouselDiagnosticSnapshot(root)
            }
            if (root != null && root.packageName?.toString() == TIKTOK_PACKAGE &&
                findInboxNameBounds(root) != null) {
                softScanCandidateFound = true
                softScanPollingActive = false
                handler.removeCallbacks(softScanPollRunnable)
                toast("Possible target spotted from a TikTok screen update; checking after the carousel settles…")
            }
        }
        // Quietly capture an exposed @handle while the user browses TikTok.
        captureVisibleIdentity()
    }

    override fun onInterrupt() {
        handler.removeCallbacksAndMessages(null)
        softScanPollingActive = false
        softScanCandidateFound = false
        refreshObservationActive = false
        refreshGestureCompleted = false
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        step = Step.IDLE
    }

    override fun onDestroy() {
        try { carouselVisualRecognizer.close() } catch (_: Exception) {}
        isConnected = false
        try { unregisterReceiver(requestReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(identityReceiver) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        softScanPollingActive = false
        softScanCandidateFound = false
        refreshObservationActive = false
        refreshGestureCompleted = false
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        var isConnected: Boolean = false
            private set

        const val ACTION_NAVIGATE = "com.cgparanoia.giveawaytracker.NAVIGATE_TIKTOK_STREAM"
        const val ACTION_CAPTURE_IDENTITY = "com.cgparanoia.giveawaytracker.CAPTURE_STREAM_IDENTITY"
        const val EXTRA_NAME = "stream_name"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
    }
}
