package com.cgparanoia.giveawaytracker

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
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
    private var carouselThumbnailTapAllowedAt = 0L
    private var lastCarouselThumbnailFrameAt = 0L
    private var carouselThumbnailTapInFlight = false
    // Remembers that the requested HUD avatar independently matched the carousel before opening.
    private var carouselThumbnailMatchUsed = false
    // Set only for a main-alarm Monitor navigation; manual thumbnail navigation is unaffected.
    private var monitorAutoOpenPending = false
    // Bounds only Monitor's Inbox LIVE carousel search; it does not limit entry or timer handling.
    private var monitorCarouselSearchStartedAt = 0L
    private var monitorCarouselSearchHandoffStarted = false
    private val monitorCarouselSearchTimeoutRunnable = object : Runnable {
        override fun run() {
            if (!monitorAutoOpenPending || step != Step.OPEN_INBOX ||
                monitorCarouselSearchHandoffStarted || monitorCarouselSearchStartedAt == 0L) return
            val elapsed = android.os.SystemClock.elapsedRealtime() - monitorCarouselSearchStartedAt
            if (elapsed <= MONITOR_CAROUSEL_SEARCH_TIMEOUT_MS) {
                handler.postDelayed(this, MONITOR_CAROUSEL_SEARCH_TIMEOUT_MS + 1L - elapsed)
                return
            }
            monitorCarouselSearchHandoffStarted = true
            android.util.Log.i("GivvyMonitor", "Monitor carousel search exceeded 25 seconds; handing control back to Fetch")
            fail("Monitor couldn't find the alarmed stream within 25 seconds. Fetch is restarting.")
            handler.postDelayed({
                if (!automationCancelled && step == Step.IDLE && !fetchRunning) beginFetch()
            }, 1200L)
        }
    }
    private var monitorTimerTapInProgress = false
    private var monitorDeadlineElapsedRealtime = 0L
    private var monitorLastTimerTapAt = 0L
    private var monitorTimerTapAttempted = false
    // Locks the giveaway-icon tap as soon as the first gesture is dispatched.
    // This prevents repeated OCR timer broadcasts from toggling the window closed.
    private var monitorGiveawayTapLocked = false
    // One submission attempt per Monitor-selected giveaway window.
    private var monitorSendCommentAttempted = false
    private var monitorSendCommentInProgress = false
    private var monitorSendCommentConfirmed = false
    // One-shot guard for TikTok's "Not enough time to join" rejection.
    private var monitorNotEnoughTimeTerminationHandled = false
    private var monitorStatsCounted = false
    // After a pink-bag tap, allow TikTok time to render the Send comment window.
    // If it is not positively detected, release the bag-tap lock and keep scanning.
    private var monitorSendCommentCheckAfterElapsedRealtime = 0L
    // After Send comment succeeds, wait for this exact stream's HUD row to vanish.
    // The HUD handoff remains independently guarded while Monitor state is cleaned up.
    private var monitorHudClearWatchActive = false
    private var monitorHudHandoffPending = false
    private var monitorHudAbsentSinceElapsedRealtime = 0L
    private val monitorHudClearWatchRunnable = object : Runnable {
        override fun run() {
            if (!monitorHudClearWatchActive || monitorHudHandoffPending ||
                !monitorAutoOpenPending || !monitorSendCommentConfirmed) {
                if (!monitorHudHandoffPending) monitorHudClearWatchActive = false
                return
            }

            val wanted = normalize(targetName)
            val activeNames = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
                .getStringSet("active_hud_names", emptySet()) ?: emptySet()
            val stillInHud = wanted.isNotBlank() && activeNames.any { normalize(it) == wanted }

            if (stillInHud) {
                // A transient HUD refresh/reappearance restarts the full confirmation period.
                monitorHudAbsentSinceElapsedRealtime = 0L
                handler.postDelayed(this, 250L)
                return
            }

            val now = android.os.SystemClock.elapsedRealtime()
            if (monitorHudAbsentSinceElapsedRealtime == 0L) {
                monitorHudAbsentSinceElapsedRealtime = now
                android.util.Log.i("GivvyMonitor", "Associated HUD row disappeared; confirming absence for 1 second")
                handler.postDelayed(this, 250L)
                return
            }

            val absentFor = now - monitorHudAbsentSinceElapsedRealtime
            if (absentFor < 1_000L) {
                handler.postDelayed(this, (1_000L - absentFor).coerceAtMost(250L))
                return
            }

            // Cleanup happens BEFORE the post-cleanup pause, Back, and Fetch restart.
            // Keep the separate handoff guard alive so cleanup cannot cancel its own delayed work.
            monitorHudHandoffPending = true
            monitorHudClearWatchActive = true
            android.util.Log.i("GivvyMonitor", "HUD row stayed absent for 1 second; cleaning Monitor state before 3-second pause")
            toast("HUD entry confirmed cleared. Cleaning up before returning to Fetch…")

            handler.removeCallbacks(monitorVerifyRunnable)
            handler.removeCallbacks(monitorTargetWatchRunnable)
            monitorAutoOpenPending = false
            setMonitorGiveawayScanActive(false)
            monitorSendCommentConfirmed = false
            monitorSendCommentCheckAfterElapsedRealtime = 0L
            monitorTimerTapInProgress = false
            monitorDeadlineElapsedRealtime = 0L
            monitorLastTimerTapAt = 0L
            monitorTimerTapAttempted = false
            monitorGiveawayTapLocked = false
            monitorSendCommentAttempted = false
            monitorSendCommentInProgress = false
            monitorHudAbsentSinceElapsedRealtime = 0L
            step = Step.IDLE

            android.util.Log.i("GivvyMonitor", "Monitor cleanup complete; waiting 3 seconds before one Back press")
            handler.postDelayed({
                if (!monitorHudHandoffPending) return@postDelayed
                if (dispatchNextPendingMonitorAlarmIfEligible()) return@postDelayed
                if (automationCancelled || !isTikTokForeground()) {
                    android.util.Log.w("GivvyMonitor", "Handoff cancelled before Back: automation cancelled or TikTok not foreground")
                    monitorHudHandoffPending = false
                    monitorHudClearWatchActive = false
                    return@postDelayed
                }
                if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
                    android.util.Log.w("GivvyMonitor", "Back failed after HUD removal and cleanup; Fetch was not restarted")
                    toast("Goblin couldn't press Back after cleanup. Fetch was not restarted.")
                    monitorHudHandoffPending = false
                    monitorHudClearWatchActive = false
                    return@postDelayed
                }

                android.util.Log.i("GivvyMonitor", "Back pressed once; waiting 1 second before restarting Fetch")
                toast("Back pressed once. Waiting 1 second, then restarting Fetch…")
                handler.postDelayed({
                    if (!monitorHudHandoffPending) return@postDelayed
                    if (!automationCancelled && step == Step.IDLE && !fetchRunning && isTikTokForeground()) {
                        monitorHudHandoffPending = false
                        monitorHudClearWatchActive = false
                        sendBroadcast(Intent(ACTION_MONITOR_PRESS_FETCH)
                            .setPackage(packageName)
                            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
                    } else {
                        android.util.Log.w("GivvyMonitor", "Fetch restart skipped: automation cancelled, Fetch already running, or TikTok not foreground")
                        monitorHudHandoffPending = false
                        monitorHudClearWatchActive = false
                    }
                }, 1_000L)
            }, 3_000L)
        }
    }
    // One-shot diagnostics for the current Monitor run.
    private var monitorCountdownDiagnosticShown = false
    private var monitorTapDiagnosticShown = false
    private val monitorTargetWatchRunnable = Runnable {
        if (monitorAutoOpenPending && step == Step.MONITOR_WAIT_TIMER &&
            !monitorCountdownDiagnosticShown) {
            toast("Monitor verified the LIVE, but hasn't positively identified the pink giveaway bag beside a countdown yet. Still watching.")
        }
    }
    private val pendingHudExpiryClosures = mutableMapOf<String, Runnable>()
    private val monitorVerifyRunnable = object : Runnable {
        override fun run() {
            if (!monitorAutoOpenPending) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (!monitorSendCommentConfirmed && monitorDeadlineElapsedRealtime > 0L &&
                now >= monitorDeadlineElapsedRealtime) {
                finishMonitorAttempt("The HUD giveaway entry expired before the Send comment window was confirmed.")
                return
            }
            if (!monitorSendCommentConfirmed && monitorTimerTapAttempted &&
                monitorSendCommentCheckAfterElapsedRealtime > 0L &&
                now >= monitorSendCommentCheckAfterElapsedRealtime) {
                retryMonitorPinkBagUntilWindow()
            }
            handler.postDelayed(this, 180L)
        }
    }
    private var pendingIdentityName = ""
    private var pendingIdentityUntil = 0L
    private var step = Step.IDLE
    private var fetchRunning = false
    private var fetchRestartPending = false
    // Ensures each Fetch activation performs the Inbox refresh swipe only once.
    private var fetchInboxRefreshStarted = false
    private var fetchWatchdogLastProgressAt = 0L
    private var fetchWatchdogRecoveryCount = 0
    private var fetchWatchdogRecoveryWindowStartedAt = 0L
    private var fetchWatchdogLastRecoveryAt = 0L
    private val fetchWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!fetchRunning) return
            val now = android.os.SystemClock.elapsedRealtime()
            val prefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("fetch_watchdog_enabled", true)) {
                fetchWatchdogLastProgressAt = now
                handler.postDelayed(this, 5_000L)
                return
            }
            val timeoutMs = prefs.getInt("fetch_watchdog_interval_seconds", 60)
                .coerceIn(30, 60) * 1000L
            if (fetchWatchdogLastProgressAt == 0L) fetchWatchdogLastProgressAt = now
            if (now - fetchWatchdogLastProgressAt >= timeoutMs) {
                recoverFetchWithWatchdog()
                return
            }
            handler.postDelayed(this, 5_000L)
        }
    }
    private var fetchSwipeStartIdentity = ""
    // Cancel blocks queued automatic handoffs until Fetch is explicitly started again.
    private var automationCancelled = false
    private val fetchedStreamNames = mutableSetOf<String>()
    private var fetchTimerTimeout: Runnable? = null
    private var fetchGiveawayObservationTimeout: Runnable? = null
    private var fetchGiveawayAnimationDetected = false
    private var fetchTransferCheckRunnable: Runnable? = null
    private var pendingFetchTransferKey = ""
    private var fetchTransferReceiptConfirmed = false
    private var fetchHudDuplicateWatchActive = false
    private var fetchHudDuplicateCandidateKey = ""
    private var fetchHudDuplicateCandidateCount = 0
    private var pendingFetchPinkBagDetected = false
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
    private val softScanPollRunnable = object : Runnable {
        override fun run() {
            if (!softScanPollingActive || step != Step.OPEN_INBOX) return
            val root = rootInActiveWindow
            if (root != null && root.packageName?.toString() == TIKTOK_PACKAGE &&
                findInboxNameBounds(root) != null) {
                softScanCandidateFound = true
                softScanPollingActive = false
                toast("Possible target spotted during swipe; checking after the carousel settles…")
                return
            }
            handler.postDelayed(this, 100L)
        }
    }

    private enum class Step { IDLE, OPEN_INBOX, FETCH_VERIFY_LIVE, FETCH_WAIT_TIMER, FETCH_ADVANCING, FETCH_SETTLING_NEXT_LIVE, MONITOR_WAIT_TIMER, OPEN_INBOX_SEARCH, ENTER_QUERY, SELECT_RESULT, OPEN_CREATOR_PROFILE, OPEN_LIVE, VERIFY_LIVE, OPEN_SAVED_LIVE }
    private data class PendingMonitorAlarm(val name: String, val deadlineElapsedRealtime: Long)
    private val pendingMonitorAlarms = mutableListOf<PendingMonitorAlarm>()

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
            if (intent?.action == ACTION_FETCH_START) {
                automationCancelled = false
                beginFetch()
                return
            }
            if (intent?.action != ACTION_NAVIGATE) return
            val requestedMonitorAlarm = intent.getBooleanExtra(EXTRA_MONITOR_AUTO_OPEN, false)
            if (automationCancelled && requestedMonitorAlarm) return
            val name = intent.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
            if (name.isBlank()) {
                toast("No stream name is available")
                return
            }
            val requestedDeadline = intent.getLongExtra(EXTRA_MONITOR_DEADLINE_ELAPSED_REALTIME, 0L)
            if (requestedMonitorAlarm && (monitorAutoOpenPending || monitorHudHandoffPending)) {
                enqueuePendingMonitorAlarm(name, requestedDeadline)
                return
            }
            setMonitorGiveawayScanActive(false)
            monitorAutoOpenPending = requestedMonitorAlarm
            // A Monitor alarm takes ownership away from Fetch. Stop Fetch without
            // navigating away from the current TikTok screen; Monitor's own
            // beginNavigation flow will perform the required Inbox handoff.
            if (monitorAutoOpenPending && fetchRunning) {
                stopFetch(
                    "Fetch paused for Monitor. Finding the alarmed stream…",
                    returnToInbox = false,
                    preserveStatsRun = true
                )
            }
            monitorTimerTapInProgress = false
            monitorDeadlineElapsedRealtime = requestedDeadline
            monitorLastTimerTapAt = 0L
            monitorTimerTapAttempted = false
            monitorGiveawayTapLocked = false
            monitorSendCommentAttempted = false
            monitorSendCommentInProgress = false
            monitorSendCommentConfirmed = false
            monitorNotEnoughTimeTerminationHandled = false
            monitorStatsCounted = false
            monitorSendCommentCheckAfterElapsedRealtime = 0L
            monitorCountdownDiagnosticShown = false
            monitorTapDiagnosticShown = false
            handler.removeCallbacks(monitorVerifyRunnable)
            handler.removeCallbacks(monitorTargetWatchRunnable)
            // If the alarm belongs to the LIVE already on screen, do not
            // back out to Inbox and search for the same creator again.
            // Hand the current room directly into Monitor's existing giveaway flow.
            if (monitorAutoOpenPending && isCurrentTikTokLive(name)) {
                targetName = name
                toast("Alarm belongs to the LIVE already open. Going straight to the giveaway…")
                onMonitorNavigationLiveConfirmed("Already on $name's LIVE. Monitor is going straight to the giveaway…")
                return
            }
            toast("Goblin navigation received: $name")
            beginNavigation(name)
        }
    }

    private val fetchControlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ScreenCaptureService.ACTION_FETCH_DUPLICATE_CANDIDATE -> onFetchDuplicateCandidate(
                    intent.getStringExtra(ScreenCaptureService.EXTRA_STREAMER).orEmpty(),
                    intent.getByteArrayExtra(ScreenCaptureService.EXTRA_THUMBNAIL)
                )
                ScreenCaptureService.ACTION_CAROUSEL_FRAME -> onCarouselThumbnailFrame(
                    intent.getByteArrayExtra(ScreenCaptureService.EXTRA_CAROUSEL_FRAME)
                )
                ACTION_FETCH_STREAM_ADDED -> onFetchStreamAdded(
                    intent.getStringExtra(EXTRA_FETCH_STREAM_NAME).orEmpty(),
                    intent.getBooleanExtra(EXTRA_FETCH_STREAM_ALREADY_PRESENT, false)
                )
                ACTION_FETCH_RECOMMENDED_LIVE_BANNER -> if (fetchRunning) {
                    restartFetchFromBeginning("TikTok's recommended LIVE streams end-of-list message appeared.")
                }
                ScreenCaptureService.ACTION_FETCH_GIVEAWAY_ANIMATION_DETECTED -> {
                    if (fetchRunning && step == Step.FETCH_WAIT_TIMER && fetchGiveawayObservationTimeout != null) {
                        fetchGiveawayAnimationDetected = true
                        android.util.Log.i("GivvyFetch", "Giveaway animation detected during 3-second observation")
                    }
                }
                ScreenCaptureService.ACTION_TIMER_DETECTED -> {
                    // HUD/Fetch keeps its existing timer event path. Monitor taps
                    // only from the separate pink-bag-plus-countdown visual match.
                    onFetchTransferDetected(
                        intent.getStringExtra(ScreenCaptureService.EXTRA_STREAMER).orEmpty(),
                        intent.getIntExtra(ScreenCaptureService.EXTRA_SECONDS, 0),
                        intent.getBooleanExtra(ScreenCaptureService.EXTRA_PINK_GIVEAWAY_BAG, false)
                    )
                }
                ScreenCaptureService.ACTION_MONITOR_GIVEAWAY_DETECTED -> handleMonitorTimerDetected(intent)
                ScreenCaptureService.ACTION_MONITOR_SEND_COMMENT_FOUND -> handleMonitorSendCommentDetected(intent)
                ACTION_FETCH_STOP -> {
                    if (fetchRestartPending) {
                        fetchRestartPending = false
                        toast("Pending Fetch restart cancelled. Your HUD entries and timers are preserved.")
                    } else if (fetchRunning) stopFetch("Fetch stopped manually. Your HUD entries are preserved.")
                }
                ACTION_CANCEL_AUTOMATIONS -> cancelAllAutomations()
                ScreenCaptureService.ACTION_MONITOR_NOT_ENOUGH_TIME -> handleMonitorNotEnoughTime()
                ACTION_FETCH_THRESHOLD_ALERT -> if (!automationCancelled) onFetchThresholdAlert(
                    intent.getStringExtra(EXTRA_FETCH_THRESHOLD_STREAM_NAME).orEmpty(),
                    intent.getLongExtra(EXTRA_FETCH_THRESHOLD_DEADLINE, 0L)
                )
                ACTION_HUD_TIMER_EXPIRED -> scheduleGiveawayWindowClose(
                    intent.getStringExtra(EXTRA_HUD_EXPIRED_STREAM_NAME).orEmpty()
                )
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        setCarouselThumbnailScanActive(false)
        carouselThumbnailTapInFlight = false
        isConnected = true
        val filter = IntentFilter(ACTION_NAVIGATE).apply { addAction(ACTION_FETCH_START) }
        val fetchFilter = IntentFilter().apply {
            addAction(ACTION_FETCH_STREAM_ADDED)
            addAction(ACTION_FETCH_RECOMMENDED_LIVE_BANNER)
            addAction(ScreenCaptureService.ACTION_FETCH_GIVEAWAY_ANIMATION_DETECTED)
            addAction(ScreenCaptureService.ACTION_TIMER_DETECTED)
            addAction(ScreenCaptureService.ACTION_MONITOR_GIVEAWAY_DETECTED)
            addAction(ScreenCaptureService.ACTION_MONITOR_SEND_COMMENT_FOUND)
            addAction(ScreenCaptureService.ACTION_FETCH_DUPLICATE_CANDIDATE)
            addAction(ScreenCaptureService.ACTION_CAROUSEL_FRAME)
            addAction(ACTION_FETCH_STOP)
            addAction(ACTION_CANCEL_AUTOMATIONS)
            addAction(ACTION_FETCH_THRESHOLD_ALERT)
            addAction(ACTION_HUD_TIMER_EXPIRED)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(requestReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(identityReceiver, IntentFilter(ACTION_CAPTURE_IDENTITY), Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(fetchControlReceiver, fetchFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(requestReceiver, filter)
            @Suppress("DEPRECATION")
            registerReceiver(identityReceiver, IntentFilter(ACTION_CAPTURE_IDENTITY))
            @Suppress("DEPRECATION")
            registerReceiver(fetchControlReceiver, fetchFilter)
        }
    }

    private fun markFetchProgress() {
        if (!fetchRunning) return
        val now = android.os.SystemClock.elapsedRealtime()
        fetchWatchdogLastProgressAt = now
        if (fetchWatchdogLastRecoveryAt > 0L &&
            now - fetchWatchdogLastRecoveryAt >= 5 * 60_000L) {
            fetchWatchdogRecoveryCount = 0
            fetchWatchdogRecoveryWindowStartedAt = 0L
        }
    }

    private fun startFetchWatchdog() {
        handler.removeCallbacks(fetchWatchdogRunnable)
        fetchWatchdogLastProgressAt = android.os.SystemClock.elapsedRealtime()
        handler.postDelayed(fetchWatchdogRunnable, 5_000L)
    }

    private fun clearMonitorStateForWatchdogRecovery() {
        if (!monitorAutoOpenPending && !monitorSendCommentInProgress &&
            !getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
                .getBoolean("monitor_giveaway_scan_active", false)) return
        handler.removeCallbacks(monitorVerifyRunnable)
        handler.removeCallbacks(monitorTargetWatchRunnable)
        handler.removeCallbacks(monitorHudClearWatchRunnable)
        monitorHudClearWatchActive = false
        monitorHudHandoffPending = false
        monitorHudAbsentSinceElapsedRealtime = 0L
        monitorAutoOpenPending = false
        monitorHudClearWatchActive = false
        monitorHudHandoffPending = false
        monitorHudAbsentSinceElapsedRealtime = 0L
        setMonitorGiveawayScanActive(false)
        monitorTimerTapInProgress = false
        monitorDeadlineElapsedRealtime = 0L
        monitorLastTimerTapAt = 0L
        monitorTimerTapAttempted = false
        monitorGiveawayTapLocked = false
        monitorSendCommentCheckAfterElapsedRealtime = 0L
        monitorSendCommentAttempted = false
        monitorSendCommentInProgress = false
        monitorSendCommentConfirmed = false
        monitorStatsCounted = false
        step = Step.IDLE
    }

    private fun recoverFetchWithWatchdog() {
        if (!fetchRunning || fetchRestartPending || automationCancelled) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (fetchWatchdogRecoveryWindowStartedAt == 0L ||
            now - fetchWatchdogRecoveryWindowStartedAt > 10 * 60_000L) {
            fetchWatchdogRecoveryWindowStartedAt = now
            fetchWatchdogRecoveryCount = 0
        }
        if (fetchWatchdogRecoveryCount >= 2) {
            stopFetch("Watchdog paused Fetch after two automatic recoveries within 10 minutes. Check TikTok, then restart Fetch manually.")
            return
        }
        fetchWatchdogRecoveryCount += 1
        fetchWatchdogLastRecoveryAt = now
        clearMonitorStateForWatchdogRecovery()
        android.util.Log.w(
            "GivvyFetch",
            "Watchdog recovery ${fetchWatchdogRecoveryCount}/2: no automation progress; step=$step"
        )
        val timeoutSeconds = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .getInt("fetch_watchdog_interval_seconds", 60).coerceIn(30, 60)
        restartFetchFromBeginning("Watchdog detected no Fetch or Monitor activity for $timeoutSeconds seconds.")
    }

    private fun beginFetch() {
        if (fetchRunning) {
            toast("Fetch is already running.")
            return
        }
        if (step != Step.IDLE) {
            toast("Finish the current Goblin navigation before starting Fetch.")
            return
        }
        fetchRestartPending = false
        fetchInboxRefreshStarted = false
        beginStatsRunIfNeeded()
        handler.removeCallbacksAndMessages(null)
        fetchedStreamNames.clear()
        targetName = ""
        fetchRunning = true
        publishFetchState(true)
        startFetchWatchdog()
        handler.post(fetchBannerWatchRunnable)
        step = Step.OPEN_INBOX
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        toast("Fetch started. Opening TikTok Inbox…")
        if (!isTikTokForeground()) {
            launchTikTokForFetch()
            return
        }
        val currentRoot = rootInActiveWindow
        if (currentRoot != null && currentRoot.packageName?.toString() == TIKTOK_PACKAGE &&
            isInboxHeadingVisible(currentRoot)) {
            openInbox(allowLoadWait = true)
        } else if (isInsideTikTokLive()) {
            if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
                stopFetch("Android couldn't leave the current LIVE to open Inbox.")
                return
            }
            // Wait for TikTok to finish leaving the room before opening Inbox.
            handler.postDelayed({ if (fetchRunning && step == Step.OPEN_INBOX) fetchContinueAfterBack(0) }, 1100L)
        } else {
            openInbox(allowLoadWait = true)
        }
    }

    private fun isInboxHeadingVisible(root: AccessibilityNodeInfo): Boolean {
        val screen = Rect()
        root.getBoundsInScreen(screen)
        return findNodes(root) { nodeText(it).equals("Inbox", ignoreCase = true) }.any { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            bounds.width() > 0 && bounds.height() > 0 &&
                bounds.centerY() <= screen.top + (screen.height() * 0.30f).toInt()
        }
    }

    private fun fetchContinueAfterBack(attempt: Int) {
        if (!fetchRunning || step != Step.OPEN_INBOX) return
        if (!isTikTokForeground()) {
            stopFetch("TikTok left the foreground while returning to Inbox.")
            return
        }
        val root = rootInActiveWindow
        if (root != null && isInboxHeadingVisible(root)) {
            openInbox(allowLoadWait = true)
            return
        }
        // If TikTok is still showing the LIVE room, retry Back. Once the room
        // has closed, let openInbox use the actual bottom Inbox tab.
        if (isInsideTikTokLive() && attempt < 2) {
            if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
                stopFetch("Android couldn't finish leaving the current LIVE.")
                return
            }
            handler.postDelayed({ fetchContinueAfterBack(attempt + 1) }, 900L)
            return
        }
        openInbox(allowLoadWait = true)
    }

    private fun launchTikTokForFetch() {
        val launchIntent = packageManager.getLaunchIntentForPackage(TIKTOK_PACKAGE)
        if (launchIntent == null) {
            stopFetch("TikTok isn't installed or Android couldn't find its launch screen.")
            return
        }
        coldLaunchPending = true
        coldLaunchHandoffStarted = false
        try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(launchIntent)
            waitForTikTokReady(0)
        } catch (_: Exception) {
            stopFetch("Android wouldn't launch TikTok. Open it once and try Fetch again.")
        }
    }

    private fun startFetchTimerTimeout() {
        cancelFetchTimerTimeout()
        val timeout = Runnable {
            fetchTimerTimeout = null
            if (fetchRunning && step == Step.FETCH_WAIT_TIMER) {
                toast("No giveaway timer found within 8 seconds. Swiping to the next channel…")
                advanceFetchToNextLive()
            }
        }
        fetchTimerTimeout = timeout
        handler.postDelayed(timeout, 8_000L)
    }

    // A channel gets up to 8 seconds to open as a LIVE. If it does not,
    // Fetch still advances with the same upward swipe instead of stopping.
    private fun startFetchLiveOpenTimeout() {
        cancelFetchTimerTimeout()
        val timeout = Runnable {
            fetchTimerTimeout = null
            if (fetchRunning && (step == Step.FETCH_VERIFY_LIVE ||
                    step == Step.FETCH_SETTLING_NEXT_LIVE)) {
                toast("No LIVE opened within 8 seconds. Swiping to the next channel…")
                advanceFetchToNextLive()
            }
        }
        fetchTimerTimeout = timeout
        handler.postDelayed(timeout, 8_000L)
    }

    private fun cancelFetchTimerTimeout() {
        fetchTimerTimeout?.let { handler.removeCallbacks(it) }
        fetchTimerTimeout = null
    }

    // The raw timer event starts a bounded receipt window. OverlayService sends
    // ACTION_FETCH_STREAM_ADDED only after it has accepted the stream into the HUD.
    private fun onFetchTransferDetected(name: String, seconds: Int, pinkBagDetected: Boolean) {
        // Screen-capture timer broadcasts can continue briefly after Fetch stops.
        // Ignore late events so they cannot restart navigation or spam notices.
        if (!fetchRunning || isMonitorSendCommentCheckActive()) return
        stopFetchGiveawayAnimationObservation()
        val prefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
        val alarmThresholdSeconds = prefs.getInt("alert_threshold_seconds", 20).coerceIn(20, 60)
        if (hudAlreadyContains(name)) {
            toast("$name is already in the HUD. Skipping the giveaway scan and moving on…")
            advanceFetchToNextLive()
            return
        }

        // HUD transfer and short-timer Monitor handoff use the same live alert
        // setting. The 4-second offset leaves a deliberate no-action gap below
        // the HUD threshold; the lower handoff boundary is strictly above 6s.
        if (seconds > alarmThresholdSeconds) {
            beginFetchTransferVerification(name, receiptConfirmed = false, pinkBagDetected = pinkBagDetected)
            return
        }
        val monitorHandoffUpperExclusive = alarmThresholdSeconds - 4
        if (seconds > 6 && seconds < monitorHandoffUpperExclusive) {
            val deadline = android.os.SystemClock.elapsedRealtime() + seconds * 1000L
            toast("$name has $seconds seconds remaining, below the ${alarmThresholdSeconds}-second Goblin Alerts setting. Stopping Fetch and handing this LIVE to Monitor…")
            onFetchThresholdAlert(name, deadline)
            return
        }

        toast("$name has $seconds seconds remaining. It does not meet the HUD-transfer or immediate Monitor-handoff range. Skipping this LIVE…")
        advanceFetchToNextLive()
    }

    private fun hudAlreadyContains(name: String): Boolean {
        val key = normalize(name)
        if (key.isBlank()) return false
        val names = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .getStringSet("active_hud_names", emptySet()) ?: emptySet()
        return names.any { normalize(it) == key }
    }

    private fun onFetchStreamAdded(name: String, alreadyPresent: Boolean) {
        if (!fetchRunning || step != Step.FETCH_WAIT_TIMER || isMonitorSendCommentCheckActive()) return
        val key = normalize(name)
        if (key.isBlank()) return
        val isNew = fetchedStreamNames.add(key)
        if (alreadyPresent || hudAlreadyContains(name)) {
            // OverlayService has confirmed this channel already had a HUD row.
            // No transfer/receipt wait is needed; move on immediately.
            toast("$name is already in the HUD. Skipping to the next LIVE…")
            advanceFetchToNextLive()
            return
        }
        beginFetchTransferVerification(name, receiptConfirmed = true, pinkBagDetected = false)
        if (isNew) toast("Giveaway timer found. Added $name to the HUD. Checking overlay receipt…")
    }

    private fun beginFetchTransferVerification(
        name: String,
        receiptConfirmed: Boolean,
        pinkBagDetected: Boolean = false
    ) {
        if (!fetchRunning || step != Step.FETCH_WAIT_TIMER) return
        stopFetchGiveawayAnimationObservation()
        val key = normalize(name)
        if (key.isBlank()) return
        if (pendingFetchTransferKey == key) {
            if (receiptConfirmed) fetchTransferReceiptConfirmed = true
            if (pinkBagDetected && !pendingFetchPinkBagDetected) {
                pendingFetchPinkBagDetected = true
                fetchTransferCheckRunnable?.let { handler.removeCallbacks(it) }
                schedulePinkBagReceiptCheck(key, elapsedMs = 0L)
            }
            return
        }
        cancelFetchTimerTimeout()
        cancelFetchTransferCheck()
        pendingFetchTransferKey = key
        markFetchProgress()
        fetchTransferReceiptConfirmed = receiptConfirmed
        pendingFetchPinkBagDetected = pinkBagDetected

        if (pinkBagDetected) {
            // A visible pink giveaway bag gets up to five seconds for the HUD
            // to acknowledge the transfer. Check frequently and advance as
            // soon as the HUD confirms; the five-second limit is absolute.
            schedulePinkBagReceiptCheck(key, elapsedMs = 0L)
            return
        }

        // No pink bag: preserve the established one-second check plus one
        // final second of grace, then continue regardless.
        val firstCheck = Runnable {
            fetchTransferCheckRunnable = null
            if (!fetchRunning || step != Step.FETCH_WAIT_TIMER || pendingFetchTransferKey != key) return@Runnable
            if (fetchTransferReceiptConfirmed) {
                toast("Overlay receipt confirmed. Fetching the next LIVE…")
                advanceFetchToNextLive()
            } else {
                val finalCheck = Runnable {
                    fetchTransferCheckRunnable = null
                    if (!fetchRunning || step != Step.FETCH_WAIT_TIMER || pendingFetchTransferKey != key) return@Runnable
                    if (!fetchTransferReceiptConfirmed) {
                        toast("Overlay receipt wasn't confirmed within 2 seconds. Continuing Fetch anyway…")
                    } else {
                        toast("Overlay receipt confirmed. Fetching the next LIVE…")
                    }
                    advanceFetchToNextLive()
                }
                fetchTransferCheckRunnable = finalCheck
                handler.postDelayed(finalCheck, 1_000L)
            }
        }
        fetchTransferCheckRunnable = firstCheck
        handler.postDelayed(firstCheck, 1_000L)
    }

    private fun schedulePinkBagReceiptCheck(key: String, elapsedMs: Long) {
        val check = Runnable {
            fetchTransferCheckRunnable = null
            if (!fetchRunning || step != Step.FETCH_WAIT_TIMER || pendingFetchTransferKey != key) return@Runnable
            if (fetchTransferReceiptConfirmed) {
                toast("Pink giveaway detected. HUD transfer confirmed; fetching the next LIVE…")
                advanceFetchToNextLive()
            } else if (elapsedMs >= 7_750L) {
                toast("Pink giveaway detected, but no HUD entry appeared within 8 seconds. Continuing Fetch anyway…")
                advanceFetchToNextLive()
            } else {
                schedulePinkBagReceiptCheck(key, elapsedMs + 250L)
            }
        }
        fetchTransferCheckRunnable = check
        handler.postDelayed(check, 250L)
    }

    private fun cancelFetchTransferCheck() {
        fetchTransferCheckRunnable?.let { handler.removeCallbacks(it) }
        fetchTransferCheckRunnable = null
        pendingFetchTransferKey = ""
        fetchTransferReceiptConfirmed = false
        pendingFetchPinkBagDetected = false
    }

    private fun advanceFetchToNextLive() {
        if (!fetchRunning || step !in setOf(
                Step.FETCH_WAIT_TIMER, Step.FETCH_VERIFY_LIVE, Step.FETCH_SETTLING_NEXT_LIVE
            )) return
        cancelFetchTimerTimeout()
        stopFetchGiveawayAnimationObservation()
        cancelFetchTransferCheck()
        cancelFetchHudDuplicateWatch()
        if (!isTikTokForeground()) {
            stopFetch("TikTok left the foreground. Fetch stopped; your HUD entries are preserved.")
            return
        }
        step = Step.FETCH_ADVANCING
        markFetchProgress()
        performFetchNextLiveSwipe()
    }

    // TikTok occasionally interrupts accessibility gestures during its LIVE
    // transition. Retry the same established swipe twice before giving up.
    private fun performFetchNextLiveSwipe(attempt: Int = 0) {
        if (!fetchRunning || step != Step.FETCH_ADVANCING) return
        if (!isTikTokForeground()) {
            stopFetch("TikTok left the foreground. Fetch stopped; your HUD entries are preserved.")
            return
        }
        fetchSwipeStartIdentity = currentFetchLiveIdentityKey()
        // Use TikTok's actual visible window bounds, not the physical display bounds.
        // This keeps the gesture inside the app content even when Android system bars,
        // display cutouts, or edge-to-edge insets change the usable screen coordinates.
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != TIKTOK_PACKAGE) {
            if (attempt < 2) {
                toast("TikTok's screen is settling. Retrying the next-LIVE swipe…")
                handler.postDelayed({ performFetchNextLiveSwipe(attempt + 1) }, 550L)
            } else {
                stopFetch("Couldn't read TikTok's screen for the next-LIVE swipe. Fetch stopped; your HUD entries are preserved.")
            }
            return
        }
        val windowBounds = Rect()
        root.getBoundsInScreen(windowBounds)
        if (windowBounds.width() <= 0 || windowBounds.height() <= 0) {
            stopFetch("TikTok's screen bounds weren't available for the next-LIVE swipe. Fetch stopped; your HUD entries are preserved.")
            return
        }
        // Center the vertical swipe in the leftmost 25% of TikTok's window.
        val x = windowBounds.left + windowBounds.width() * 0.125f
        val startY = windowBounds.top + windowBounds.height() * 0.78f
        val endY = windowBounds.top + windowBounds.height() * 0.22f
        val path = Path().apply { moveTo(x, startY); lineTo(x, endY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!fetchRunning || step != Step.FETCH_ADVANCING) return
                // Keep OCR broadcasts gated while TikTok transitions to the next
                // LIVE. Only begin the 8-second scan after the new LIVE view is ready.
                step = Step.FETCH_SETTLING_NEXT_LIVE
                markFetchProgress()
                startFetchLiveOpenTimeout()
                handler.postDelayed({ verifyNextFetchLive() }, 1400L)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (!fetchRunning || step != Step.FETCH_ADVANCING) return
                if (attempt < 2) {
                    toast("Swipe was interrupted. Retrying the next-channel swipe…")
                    handler.postDelayed({ performFetchNextLiveSwipe(attempt + 1) }, 550L)
                } else {
                    stopFetch("TikTok interrupted three next-channel swipes. Fetch stopped; your HUD entries are preserved.")
                }
            }
        }, handler)
        if (!accepted) {
            if (attempt < 2) {
                toast("Swipe wasn't accepted. Retrying the next-channel swipe…")
                handler.postDelayed({ performFetchNextLiveSwipe(attempt + 1) }, 550L)
            } else {
                stopFetch("Android rejected three next-channel swipe attempts. Fetch stopped; your HUD entries are preserved.")
            }
        }
    }


    // Read the creator label from TikTok's LIVE accessibility tree and compare
    // it with the HUD's normalized-name snapshot. Search the full visible tree:
    // TikTok can place/expose the creator label differently between LIVE layouts.
    private fun findVisibleHudDuplicate(): String? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != TIKTOK_PACKAGE) return null
        val hudNames = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .getStringSet("active_hud_names", emptySet()) ?: emptySet()
        if (hudNames.isEmpty()) return null
        val normalizedHudNames = hudNames.map { normalize(it) }.filter { it.isNotBlank() }.toSet()
        return findNodes(root) { node ->
            val label = nodeText(node).trim().removePrefix("@").trim()
            if (!node.isVisibleToUser || label.length !in 3..40 || normalize(label).isBlank()) false else {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                bounds.width() > 0 && bounds.height() > 0 &&
                    normalize(label) in normalizedHudNames
            }
        }.firstOrNull()?.let { nodeText(it).trim().removePrefix("@").trim() }
    }

    // Keep checking the visible LIVE creator name while giveaway detection and
    // the HUD receipt workflow run. A confident existing-HUD match takes
    // navigation control immediately; advanceFetchToNextLive is the single
    // guarded transition, so a timer/receipt callback cannot cause a second swipe.
    // While Monitor is verifying the giveaway panel and its Send comment button,
    // Fetch must not let duplicate-HUD detection take control of navigation.
    // This gate ends when Send comment is confirmed or Monitor takes the no-button path.
    private fun isMonitorSendCommentCheckActive(): Boolean =
        monitorAutoOpenPending &&
            (monitorTimerTapInProgress || monitorTimerTapAttempted) &&
            !monitorSendCommentConfirmed

    private fun startFetchHudDuplicateWatch() {
        cancelFetchHudDuplicateWatch()
        fetchHudDuplicateCandidateKey = ""
        fetchHudDuplicateCandidateCount = 0
        fetchHudDuplicateWatchActive = true
        handler.post(fetchHudDuplicateWatchRunnable)
    }

    private fun confirmFetchDuplicate(key: String, displayName: String) {
        if (isMonitorSendCommentCheckActive()) return
        if (key == fetchHudDuplicateCandidateKey) fetchHudDuplicateCandidateCount++
        else {
            fetchHudDuplicateCandidateKey = key
            fetchHudDuplicateCandidateCount = 1
        }
        if (fetchHudDuplicateCandidateCount >= 2 && fetchRunning && step == Step.FETCH_WAIT_TIMER) {
            toast("${displayName} matches a stream already in the HUD. Skipping this channel…")
            advanceFetchToNextLive()
        }
    }

    private fun thumbnailHash(bytes: ByteArray): Long? {
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val tiny = Bitmap.createScaledBitmap(source, 8, 8, true)
        if (tiny !== source) source.recycle()
        val luminance = IntArray(64)
        var total = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            val pixel = tiny.getPixel(x, y)
            val value = (((pixel shr 16) and 0xff) * 299 +
                ((pixel shr 8) and 0xff) * 587 + (pixel and 0xff) * 114) / 1000
            luminance[y * 8 + x] = value
            total += value
        }
        tiny.recycle()
        val average = total / 64
        var hash = 0L
        for (i in luminance.indices) if (luminance[i] >= average) hash = hash or (1L shl i)
        return hash
    }

    private fun onFetchDuplicateCandidate(name: String, thumbnailBytes: ByteArray?) {
        if (!fetchRunning || step != Step.FETCH_WAIT_TIMER || isMonitorSendCommentCheckActive() || name.isBlank() || thumbnailBytes == null) return
        val currentName = normalize(name)
        if (currentName.length < 4) return
        val prefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
        val hudNames = prefs.getStringSet("active_hud_names", emptySet()) ?: emptySet()
        val currentHash = thumbnailHash(thumbnailBytes) ?: return
        for (hudName in hudNames) {
            val hudKey = normalize(hudName)
            if (minOf(currentName.length, hudKey.length) < 4 || currentName.take(4) != hudKey.take(4)) continue
            val encoded = prefs.getString("thumbnail_v4_$hudKey", null) ?: continue
            val storedBytes = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: Exception) { continue }
            val storedHash = thumbnailHash(storedBytes) ?: continue
            if (java.lang.Long.bitCount(currentHash xor storedHash) <= 12) {
                confirmFetchDuplicate("thumb:${currentName.take(5)}:${hudKey}", name)
                return
            }
        }
    }

    private fun setCarouselThumbnailScanActive(active: Boolean) {
        getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("carousel_thumbnail_scan_active", active).apply()
        if (!active) carouselThumbnailTapAllowedAt = 0L
    }

    private data class CarouselThumbnailCandidate(
        val x: Int, val y: Int, val size: Int, val distance: Int
    )

    private fun hashBitmapRegion(bitmap: Bitmap, left: Int, top: Int, size: Int): Long {
        val luminance = IntArray(64)
        var total = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            val px = (left + ((x + 0.5f) * size / 8f).toInt()).coerceIn(0, bitmap.width - 1)
            val py = (top + ((y + 0.5f) * size / 8f).toInt()).coerceIn(0, bitmap.height - 1)
            val pixel = bitmap.getPixel(px, py)
            val value = (((pixel shr 16) and 0xff) * 299 +
                ((pixel shr 8) and 0xff) * 587 + (pixel and 0xff) * 114) / 1000
            luminance[y * 8 + x] = value
            total += value
        }
        val average = total / 64
        var hash = 0L
        for (i in luminance.indices) if (luminance[i] >= average) hash = hash or (1L shl i)
        return hash
    }

    private fun thumbnailDifferenceHash(bytes: ByteArray): Long? {
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val tiny = Bitmap.createScaledBitmap(source, 9, 8, true)
        if (tiny !== source) source.recycle()
        val values = IntArray(72)
        for (y in 0 until 8) for (x in 0 until 9) {
            val pixel = tiny.getPixel(x, y)
            values[y * 9 + x] = (((pixel shr 16) and 0xff) * 299 +
                ((pixel shr 8) and 0xff) * 587 + (pixel and 0xff) * 114) / 1000
        }
        tiny.recycle()
        var hash = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            if (values[y * 9 + x] > values[y * 9 + x + 1]) {
                hash = hash or (1L shl (y * 8 + x))
            }
        }
        return hash
    }

    private fun differenceHashBitmapRegion(bitmap: Bitmap, left: Int, top: Int, size: Int): Long {
        val values = IntArray(72)
        for (y in 0 until 8) for (x in 0 until 9) {
            val px = (left + ((x + 0.5f) * size / 9f).toInt()).coerceIn(0, bitmap.width - 1)
            val py = (top + ((y + 0.5f) * size / 8f).toInt()).coerceIn(0, bitmap.height - 1)
            val pixel = bitmap.getPixel(px, py)
            values[y * 9 + x] = (((pixel shr 16) and 0xff) * 299 +
                ((pixel shr 8) and 0xff) * 587 + (pixel and 0xff) * 114) / 1000
        }
        var hash = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            if (values[y * 9 + x] > values[y * 9 + x + 1]) {
                hash = hash or (1L shl (y * 8 + x))
            }
        }
        return hash
    }

    private fun findCarouselThumbnailPoint(
        frame: Bitmap, targetHash: Long, targetDifferenceHash: Long, matchArea: Rect
    ): Pair<Int, Int>? {
        val area = Rect(matchArea)
        if (!area.intersect(Rect(0, 0, frame.width, frame.height))) return null
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        // Search a wider range of avatar sizes with denser overlapping samples.
        val sizes = intArrayOf(30, 36, 42, 48, 54, 60, 66, 72, 78, 84, 92, 100, 108, 116)
            .map { (it * density).toInt().coerceAtLeast(24) }
            .filter { it <= area.width() && it <= area.height() }
        val candidates = mutableListOf<CarouselThumbnailCandidate>()
        val maxDistance = 8
        for (size in sizes) {
            val step = maxOf((4f * density).toInt(), size / 8).coerceAtLeast(1)
            var top = area.top
            while (top + size <= area.bottom) {
                var left = area.left
                while (left + size <= area.right) {
                    val averageDistance = java.lang.Long.bitCount(
                        hashBitmapRegion(frame, left, top, size) xor targetHash
                    )
                    val differenceDistance = java.lang.Long.bitCount(
                        differenceHashBitmapRegion(frame, left, top, size) xor targetDifferenceHash
                    )
                    if (averageDistance <= maxDistance && differenceDistance <= 24) {
                        val combinedDistance = averageDistance + differenceDistance / 3
                        val candidate = CarouselThumbnailCandidate(
                            left + size / 2, top + size / 2, size, combinedDistance
                        )
                        val nearby = candidates.indexOfFirst {
                            kotlin.math.hypot(
                                (it.x - candidate.x).toDouble(),
                                (it.y - candidate.y).toDouble()
                            ) < maxOf(it.size, candidate.size) * 0.70
                        }
                        if (nearby < 0) candidates.add(candidate)
                        else if (combinedDistance < candidates[nearby].distance) candidates[nearby] = candidate
                    }
                    left += step
                }
                top += step
            }
        }
        val ranked = candidates.sortedBy { it.distance }
        val best = ranked.firstOrNull() ?: return null
        val secondDistinct = ranked.drop(1).firstOrNull {
            kotlin.math.hypot(
                (it.x - best.x).toDouble(), (it.y - best.y).toDouble()
            ) >= maxOf(it.size, best.size) * 0.75
        }
        // Refuse two spatially separate, nearly equal matches rather than risk
        // opening a different creator with a similar avatar.
        if (secondDistinct != null && secondDistinct.distance <= best.distance + 1) return null
        return best.x to best.y
    }

    private fun onCarouselThumbnailFrame(frameBytes: ByteArray?) {
        if (frameBytes == null || step != Step.OPEN_INBOX || carouselThumbnailTapInFlight) return
        val prefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("carousel_thumbnail_scan_active", false)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < carouselThumbnailTapAllowedAt || now - lastCarouselThumbnailFrameAt < 120L) return
        lastCarouselThumbnailFrameAt = now
        if (!isTikTokForeground()) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != TIKTOK_PACKAGE || findInboxNameBounds(root) != null) return

        val targetKey = normalize(targetName)
        if (targetKey.isBlank()) return
        val hudNames = prefs.getStringSet("active_hud_names", emptySet()) ?: emptySet()
        if (targetKey !in hudNames) return
        val encoded = prefs.getString("thumbnail_v4_$targetKey", null) ?: return
        val storedBytes = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: Exception) { return }
        val targetHash = thumbnailHash(storedBytes) ?: return
        val targetDifferenceHash = thumbnailDifferenceHash(storedBytes) ?: return
        val frame = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size) ?: return
        val matchArea = carouselMatchRect(root)
        val point = if (matchArea == null) null else
            findCarouselThumbnailPoint(frame, targetHash, targetDifferenceHash, matchArea)
        frame.recycle()
        if (point == null) return

        // During a swipe, signal the gesture controller to release at the next
        // segment edge. Never tap coordinates from a moving carousel frame.
        if (softScanPollingActive) {
            softScanCandidateFound = true
            toast("HUD thumbnail spotted during scroll; stopping to confirm $targetName…")
            return
        }

        val latestRoot = rootInActiveWindow ?: return
        if (latestRoot.packageName?.toString() != TIKTOK_PACKAGE ||
            findInboxNameBounds(latestRoot) != null) return
        val latestArea = carouselMatchRect(latestRoot) ?: return
        if (!latestArea.contains(point.first, point.second)) return

        carouselThumbnailTapInFlight = true
        carouselThumbnailMatchUsed = true
        setCarouselThumbnailScanActive(false)
        step = Step.VERIFY_LIVE
        toast("HUD thumbnail matched $targetName; opening the matching LIVE…")
        val path = Path().apply { moveTo(point.first.toFloat(), point.second.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 75L)).build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                toast("Matching stream thumbnail tapped; verifying $targetName…")
                handler.postDelayed({ verifyLiveOpened() }, 1800L)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                carouselThumbnailTapInFlight = false
                fail("Android cancelled the matching stream-thumbnail tap for $targetName")
            }
        }, handler)
        if (!accepted) {
            carouselThumbnailTapInFlight = false
            fail("Android rejected the matching stream-thumbnail tap for $targetName")
        }
    }

    private fun cancelFetchHudDuplicateWatch() {
        fetchHudDuplicateWatchActive = false
        handler.removeCallbacks(fetchHudDuplicateWatchRunnable)
    }

    private val fetchHudDuplicateWatchRunnable = object : Runnable {
        override fun run() {
            if (!fetchHudDuplicateWatchActive) return
            if (!fetchRunning || step != Step.FETCH_WAIT_TIMER) {
                cancelFetchHudDuplicateWatch()
                return
            }
            if (isMonitorSendCommentCheckActive()) {
                handler.postDelayed(this, 250L)
                return
            }
            val duplicateName = findVisibleHudDuplicate()
            if (duplicateName != null) {
                confirmFetchDuplicate("name:${normalize(duplicateName)}", duplicateName)
                if (!fetchRunning || step != Step.FETCH_WAIT_TIMER) return
            } else if (fetchHudDuplicateCandidateKey.startsWith("name:")) {
                fetchHudDuplicateCandidateKey = ""
                fetchHudDuplicateCandidateCount = 0
            }
            handler.postDelayed(this, 250L)
        }
    }


    private fun stopFetchGiveawayAnimationObservation() {
        fetchGiveawayObservationTimeout?.let { handler.removeCallbacks(it) }
        fetchGiveawayObservationTimeout = null
        fetchGiveawayAnimationDetected = false
        getSharedPreferences("overlay_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("fetch_giveaway_animation_observation_active", false).apply()
    }

    private fun startFetchGiveawayAnimationObservation() {
        stopFetchGiveawayAnimationObservation()
        fetchGiveawayAnimationDetected = false
        getSharedPreferences("overlay_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("fetch_giveaway_animation_observation_active", true).apply()
        val observation = Runnable {
            fetchGiveawayObservationTimeout = null
            getSharedPreferences("overlay_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("fetch_giveaway_animation_observation_active", false).apply()
            if (!fetchRunning || step != Step.FETCH_WAIT_TIMER) return@Runnable
            if (fetchGiveawayAnimationDetected) {
                fetchGiveawayAnimationDetected = false
                toast("Giveaway animation detected. Waiting up to 8 seconds for the HUD timer…")
                startFetchTimerTimeout()
            } else {
                toast("No giveaway animation detected. Skipping the 8-second wait…")
                advanceFetchToNextLive()
            }
        }
        fetchGiveawayObservationTimeout = observation
        handler.postDelayed(observation, 3_000L)
    }

    private fun beginFetchGiveawayScan(nextLive: Boolean, expectedStep: Step) {
        if (!fetchRunning || step != expectedStep) return
        if (!isTikTokForeground()) {
            stopFetch("TikTok left the foreground before the LIVE scan started.")
            return
        }
        cancelFetchTimerTimeout()
        stopFetchGiveawayAnimationObservation()
        step = Step.FETCH_WAIT_TIMER
        markFetchProgress()
        startFetchHudDuplicateWatch()
        val animationDetectionEnabled = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .getBoolean("fetch_giveaway_animation_detection_enabled", false)
        if (animationDetectionEnabled) {
            if (nextLive) {
                toast("Next LIVE is ready. Checking the timer area for giveaway animation (3 seconds)…")
            } else {
                toast("LIVE opened. Checking the timer area for giveaway animation (3 seconds)…")
            }
            startFetchGiveawayAnimationObservation()
        } else {
            if (nextLive) {
                toast("Next LIVE is ready. Checking for giveaway timer (8 seconds)…")
            } else {
                toast("LIVE opened. Checking for giveaway timer (8 seconds)…")
            }
            startFetchTimerTimeout()
        }
    }

    private fun verifyNextFetchLive(attempt: Int = 0) {
        if (!fetchRunning || step != Step.FETCH_SETTLING_NEXT_LIVE) return
        if (!isTikTokForeground()) {
            stopFetch("TikTok left the foreground. Fetch stopped; your HUD entries are preserved.")
            return
        }
        if (isInsideTikTokLive()) {
            // Fetch's LIVE-to-LIVE swipe verification is separate from
            // Monitor's horizontal Inbox carousel search. A repeated identity
            // during settling is retried briefly, but never restarts Fetch:
            // continue the normal scan/advance cycle after the final retry.
            val currentIdentity = currentFetchLiveIdentityKey()
            val previousIdentity = fetchSwipeStartIdentity
            if (previousIdentity.isNotBlank() && currentIdentity == previousIdentity &&
                attempt < 3) {
                handler.postDelayed({ verifyNextFetchLive(attempt + 1) }, 700L)
                return
            }
            fetchSwipeStartIdentity = ""
            beginFetchGiveawayScan(nextLive = true, expectedStep = Step.FETCH_SETTLING_NEXT_LIVE)
        } else {
            // Keep checking during the 8-second LIVE-open window. Its timeout
            // owns the fallback and will trigger the upward swipe automatically.
            handler.postDelayed({ verifyNextFetchLive(attempt + 1) }, 400L)
        }
    }

    /** Only one unambiguous @handle in the upper LIVE header is accepted as identity. */
    private fun currentFetchLiveIdentityKey(): String {
        if (!isTikTokForeground() || !isInsideTikTokLive()) return ""
        val root = rootInActiveWindow ?: return ""
        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return ""
        val handles = findNodes(root) { node ->
            if (!node.isVisibleToUser) false else {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                bounds.width() > 0 && bounds.height() > 0 && bounds.top >= screen.top &&
                    bounds.top <= screen.top + (screen.height() * 0.40f).toInt() &&
                    Regex("@([A-Za-z0-9._]{2,24})").containsMatchIn(nodeText(node))
            }
        }.mapNotNull { node ->
            Regex("@([A-Za-z0-9._]{2,24})").find(nodeText(node))?.groupValues?.getOrNull(1)?.let(::normalize)
        }.filter { it.isNotBlank() }.distinct()
        return handles.singleOrNull().orEmpty()
    }

    private fun verifyFetchLiveOpened(attempt: Int = 0) {
        if (!fetchRunning || step != Step.FETCH_VERIFY_LIVE) return
        if (!isTikTokForeground()) {
            stopFetch("TikTok left the foreground before the LIVE opened.")
            return
        }
        if (isInsideTikTokLive()) {
            beginFetchGiveawayScan(nextLive = false, expectedStep = Step.FETCH_VERIFY_LIVE)
        } else {
            // A non-LIVE Inbox item is not a fatal error. The 8-second
            // live-open timeout will advance to the next channel by swiping.
            handler.postDelayed({ verifyFetchLiveOpened(attempt + 1) }, 400L)
        }
    }

    private fun fetchSelectFirstVisibleStream(attempt: Int = 0) {
        if (!fetchRunning || step != Step.OPEN_INBOX) return
        if (!isTikTokForeground()) {
            stopFetch("TikTok left the foreground while opening Inbox.")
            return
        }
        val root = rootInActiveWindow
        if (root == null) {
            if (attempt < 20) handler.postDelayed({ fetchSelectFirstVisibleStream(attempt + 1) }, 350L)
            else stopFetch("Couldn't read the Inbox stream carousel.")
            return
        }
        val target = carouselTargetRect(root)
        if (target == null || target.width() < 50 || target.height() < 25) {
            stopFetch("Set Settings > Targeting > Carousel Swipe Location before using Fetch.")
            return
        }
        val excluded = setOf("live", "inbox", "search", "seeall", "viewall", "activity",
            "messages", "notifications", "friends", "follow", "following", "foryou", "home", "profile",
            "shop", "discover", "recommended", "watchlive", "livenow", "message", "share")
        val candidates = findNodes(root) { node ->
            val label = nodeText(node)
            val key = normalize(label)
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            label.length in 3..40 && key.length >= 3 && label.any { it.isLetter() } &&
                key !in excluded && node.isVisibleToUser && bounds.width() > 0 && bounds.height() > 0 &&
                Rect.intersects(bounds, target)
        }.mapNotNull { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (!bounds.intersect(target) || bounds.width() <= 0 || bounds.height() <= 0) null
            else Triple(normalize(nodeText(node)), nodeText(node), bounds)
        }.distinctBy { it.first }
            .sortedWith(compareBy<Triple<String, String, Rect>> { it.third.left }.thenBy { it.third.top })
        // Prefer the creator whose label is closest to (but still left of)
        // the carousel center. If no label is left of center, choose the nearest
        // visible candidate rather than jumping to the far-left edge.
        val carouselCenterX = target.centerX()
        val first = candidates
            .filter { it.third.centerX() < carouselCenterX }
            .maxByOrNull { it.third.centerX() }
            ?: candidates.minByOrNull {
                kotlin.math.abs(it.third.centerX() - carouselCenterX)
            }
        if (first == null) {
            if (attempt < 20) handler.postDelayed({ fetchSelectFirstVisibleStream(attempt + 1) }, 400L)
            else stopFetch("No stream name was found inside Carousel Swipe Location. Adjust the target box and retry.")
            return
        }
        val bounds = first.third
        val tapPath = Path().apply { moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat()) }
        val tap = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(tapPath, 0L, 85L)).build()
        step = Step.FETCH_VERIFY_LIVE
        markFetchProgress()
        val accepted = dispatchGesture(tap, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                startFetchLiveOpenTimeout()
                handler.postDelayed({ verifyFetchLiveOpened() }, 1500L)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                stopFetch("Android cancelled the first-stream selection.")
            }
        }, handler)
        if (!accepted) stopFetch("Android rejected the first-stream selection gesture.")
        else toast("Opening the LIVE stream just left of carousel center: ${first.second}")
    }

    private fun enqueuePendingMonitorAlarm(name: String, deadlineElapsedRealtime: Long) {
        val key = normalize(name)
        if (key.isBlank() || deadlineElapsedRealtime <= 0L) return
        if (monitorAutoOpenPending && normalize(targetName) == key) {
            android.util.Log.i("GivvyMonitor", "Ignoring duplicate alarm for the Monitor target already in progress: $name")
            return
        }
        if (pendingMonitorAlarms.any { normalize(it.name) == key }) {
            android.util.Log.i("GivvyMonitor", "Ignoring duplicate queued HUD alarm for $name")
            return
        }
        if (pendingMonitorAlarms.size >= 10) {
            android.util.Log.w("GivvyMonitor", "Pending HUD alarm queue is full; dropping $name")
            toast("Monitor is busy and its pending alarm queue is full. Skipping $name.")
            return
        }
        pendingMonitorAlarms.add(PendingMonitorAlarm(name, deadlineElapsedRealtime))
        val remaining = ((deadlineElapsedRealtime - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L) / 1000L)
        android.util.Log.i("GivvyMonitor", "Queued HUD alarm for $name while Monitor owns TikTok; about ${remaining}s remain")
        toast("Monitor is busy. Queued the HUD alarm for $name.")
    }

    // Called only after the current Monitor attempt has released TikTok.
    // A queued alarm is usable only when its original HUD deadline is still
    // at least 20 seconds away; stale alarms are discarded permanently.
    private fun dispatchNextPendingMonitorAlarmIfEligible(): Boolean {
        if (automationCancelled) return false
        while (pendingMonitorAlarms.isNotEmpty()) {
            val pending = pendingMonitorAlarms.removeAt(0)
            val remainingMs = pending.deadlineElapsedRealtime - android.os.SystemClock.elapsedRealtime()
            if (remainingMs < 20_000L) {
                val remainingSeconds = (remainingMs.coerceAtLeast(0L) / 1000L)
                android.util.Log.i("GivvyMonitor", "Discarding pending HUD alarm for ${pending.name}: only ${remainingSeconds}s remain; 20s minimum required")
                toast("Pending alarm for ${pending.name} abandoned: fewer than 20 seconds remain.")
                continue
            }

            val remainingSeconds = remainingMs / 1000L
            android.util.Log.i("GivvyMonitor", "Releasing Monitor for pending HUD alarm ${pending.name}; ${remainingSeconds}s remain")
            toast("Monitor finished. Starting pending alarm for ${pending.name} with ${remainingSeconds}s remaining…")
            // Clear the completion guard before broadcasting so requestReceiver
            // starts this alarm instead of adding it back to the queue.
            monitorHudHandoffPending = false
            monitorHudClearWatchActive = false
            sendBroadcast(Intent(ACTION_NAVIGATE)
                .setPackage(packageName)
                .putExtra(EXTRA_NAME, pending.name)
                .putExtra(EXTRA_MONITOR_AUTO_OPEN, true)
                .putExtra(EXTRA_MONITOR_DEADLINE_ELAPSED_REALTIME, pending.deadlineElapsedRealtime)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
            return true
        }
        return false
    }

    private fun onFetchThresholdAlert(name: String, deadlineElapsedRealtime: Long) {
        if (automationCancelled || !fetchRunning) return
        val channel = name.trim().removePrefix("@").trim()
        if (channel.isBlank()) return

        // Stop Fetch first, then hand its exact threshold-triggering HUD entry
        // directly into Monitor's normal LIVE-verification/giveaway-entry flow.
        val alreadyOnTarget = isCurrentTikTokLive(channel)
        targetName = channel
        stopFetch("Fetch stopped by threshold alert for $channel. Monitor taking over…", returnToInbox = false, preserveStatsRun = true)

        setMonitorGiveawayScanActive(false)
        monitorAutoOpenPending = true
        monitorTimerTapInProgress = false
        monitorDeadlineElapsedRealtime = deadlineElapsedRealtime
        monitorLastTimerTapAt = 0L
        monitorTimerTapAttempted = false
        monitorGiveawayTapLocked = false
        monitorSendCommentAttempted = false
        monitorSendCommentInProgress = false
        monitorSendCommentConfirmed = false
        monitorStatsCounted = false
        monitorCountdownDiagnosticShown = false
        monitorTapDiagnosticShown = false
        handler.removeCallbacks(monitorVerifyRunnable)
        handler.removeCallbacks(monitorTargetWatchRunnable)

        if (alreadyOnTarget) {
            onMonitorNavigationLiveConfirmed("Fetch ended on the target LIVE. Monitor is taking over…")
            return
        }

        // Allow the Fetch stopped state to publish before Monitor starts its
        // existing target-channel navigation sequence.
        handler.postDelayed({
            if (!fetchRunning && monitorAutoOpenPending && step == Step.IDLE) {
                beginNavigation(channel)
            }
        }, 250L)
    }

    private fun scheduleGiveawayWindowClose(name: String) {
        if (automationCancelled) return
        val channel = name.trim().removePrefix("@").trim()
        val key = normalize(channel)
        if (key.isBlank()) return

        // Replace only a duplicate pending expiry for this same channel.
        pendingHudExpiryClosures.remove(key)?.let { handler.removeCallbacks(it) }
        val closeRunnable = Runnable {
            pendingHudExpiryClosures.remove(key)

            // Keep the giveaway panel open while the visual Send comment scan is
            // active. If it is found, the confirmed click may use this same close
            // path afterward; if not, Fetch owns the normal handoff.
            if (monitorAutoOpenPending &&
                normalize(channel) == normalize(targetName) &&
                !monitorSendCommentConfirmed) {
                // Monitor owns this target until its HUD deadline. Its deadline
                // watcher performs the single Back/Fetch handoff after expiry.
                return@Runnable
            }

            // The Monitor handoff is intentionally limited to the exact stream
            // selected by the main-alert handoff and only after Send comment's
            // single attempt has finished. The HUD expiry event starts the
            // existing two-second delay above; no other stream can trigger this.
            val isCompletedMonitorTarget =
                monitorAutoOpenPending &&
                monitorSendCommentAttempted &&
                !monitorSendCommentInProgress &&
                monitorSendCommentConfirmed &&
                normalize(channel) == normalize(targetName)

            if (isCompletedMonitorTarget) {
                // The successful Send comment tap is not the handoff trigger.
                // Wait for this exact stream's HUD row to disappear, then the
                // watcher waits two more seconds before one Back and Fetch.
                startMonitorHudClearWatch()
                return@Runnable
            }

            // Preserve the original expiry behavior for non-Monitor streams.
            if (fetchRunning || step != Step.IDLE || !isTikTokForeground()) return@Runnable
            if (!isCurrentTikTokLive(channel)) return@Runnable
            val root = rootInActiveWindow ?: return@Runnable
            if (root.packageName?.toString() != TIKTOK_PACKAGE ||
                !isMonitorCommentWindowVisible(root)) return@Runnable
            if (performGlobalAction(GLOBAL_ACTION_BACK)) {
                toast("Giveaway window closed. Staying in the LIVE stream.")
            }
        }
        pendingHudExpiryClosures[key] = closeRunnable
        handler.postDelayed(closeRunnable, 2000L)
    }

    private fun isCurrentTikTokLive(name: String): Boolean {
        if (!isTikTokForeground() || !isInsideTikTokLive()) return false
        val root = rootInActiveWindow ?: return false
        val wanted = normalize(name)
        if (wanted.length < 4) return false
        val screen = Rect()
        root.getBoundsInScreen(screen)
        return findNodes(root) { node ->
            if (!node.isVisibleToUser) false else {
                val label = nodeText(node).trim().removePrefix("@").trim()
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                normalize(label) == wanted && bounds.width() > 0 && bounds.height() > 0 &&
                    bounds.top <= screen.top + (screen.height() * 0.45f).toInt()
            }
        }.isNotEmpty()
    }

    private fun cancelAllAutomations() {
        setCarouselThumbnailScanActive(false)
        carouselThumbnailTapInFlight = false
        automationCancelled = true
        fetchRestartPending = false
        endStatsRun()
        cancelFetchTimerTimeout()
        stopFetchGiveawayAnimationObservation()
        cancelFetchTransferCheck()
        cancelFetchHudDuplicateWatch()
        handler.removeCallbacksAndMessages(null)
        pendingHudExpiryClosures.clear()
        fetchRunning = false
        fetchWatchdogLastProgressAt = 0L
        handler.removeCallbacks(fetchWatchdogRunnable)
        publishFetchState(false)
        step = Step.IDLE
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        softScanPollingActive = false
        softScanCandidateFound = false
        refreshObservationActive = false
        refreshGestureCompleted = false
        fetchedStreamNames.clear()
        pendingFetchTransferKey = ""
        fetchTransferReceiptConfirmed = false
        pendingFetchPinkBagDetected = false
        monitorAutoOpenPending = false
        pendingMonitorAlarms.clear()
        setMonitorGiveawayScanActive(false)
        monitorTimerTapInProgress = false
        monitorDeadlineElapsedRealtime = 0L
        monitorLastTimerTapAt = 0L
        monitorTimerTapAttempted = false
        monitorGiveawayTapLocked = false
        monitorSendCommentAttempted = false
        monitorSendCommentInProgress = false
        monitorSendCommentConfirmed = false
        monitorStatsCounted = false
        monitorCountdownDiagnosticShown = false
        monitorTapDiagnosticShown = false
        getSharedPreferences("overlay_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("monitor_enabled", false)
            .putBoolean("fetch_running", false)
            .apply()
        toast("All automation stopped. HUD timers are still running.")
    }

    private fun restartFetchFromBeginning(reason: String) {
        if (!fetchRunning || fetchRestartPending || automationCancelled) return
        fetchRestartPending = true
        fetchSwipeStartIdentity = ""
        // Back out of the LIVE to the recommended-stream carousel first.
        // stopFetch schedules that Back press after 300 ms; wait a further
        // 1 second before starting Fetch so TikTok can settle on the carousel.
        stopFetch("$reason Restarting Fetch from the beginning; your HUD entries and timers are preserved.", returnToInbox = true, preserveStatsRun = true)
        handler.postDelayed({
            if (!fetchRestartPending) return@postDelayed
            fetchRestartPending = false
            if (automationCancelled || step != Step.IDLE || fetchRunning) return@postDelayed
            beginFetch()
        }, 1_300L)
    }

    private fun stopFetch(
        message: String,
        normalCompletion: Boolean = false,
        returnToInbox: Boolean = true,
        preserveStatsRun: Boolean = false
    ) {
        // Only TikTok's recognized end-of-list banner is a normal Fetch finish.
        // Manual stops and every error path keep the default false value.
        val autoSelectAfterNormalCompletion = normalCompletion && fetchRunning
        fetchSwipeStartIdentity = ""
        cancelFetchTimerTimeout()
        stopFetchGiveawayAnimationObservation()
        cancelFetchTransferCheck()
        cancelFetchHudDuplicateWatch()
        fetchRunning = false
        fetchWatchdogLastProgressAt = 0L
        handler.removeCallbacks(fetchWatchdogRunnable)
        publishFetchState(false)
        step = Step.IDLE
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        softScanPollingActive = false
        softScanCandidateFound = false
        refreshObservationActive = false
        refreshGestureCompleted = false
        handler.removeCallbacksAndMessages(null)
        fetchedStreamNames.clear()
        toast(message)
        // Existing manual/error/normal stops retain their Back-to-Inbox behavior.
        // Threshold navigation opts out because beginNavigation owns that handoff.
        if (returnToInbox) {
            handler.postDelayed({
                if (isTikTokForeground() && isInsideTikTokLive()) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }, 300L)
        }
        // Let the existing Back-to-Inbox handoff settle before navigation.
        if (autoSelectAfterNormalCompletion) {
            handler.postDelayed({
                if (!fetchRunning) sendBroadcast(Intent(ACTION_FETCH_AUTO_SELECT_SHORTEST).setPackage(packageName))
            }, 1000L)
        }
    }

    private fun publishFetchState(running: Boolean) {
        getSharedPreferences("overlay_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("fetch_running", running).apply()
        sendBroadcast(Intent(ACTION_FETCH_STATE_CHANGED).setPackage(packageName)
            .putExtra(EXTRA_FETCH_RUNNING, running))
    }

    private fun beginNavigation(name: String) {
        setCarouselThumbnailScanActive(false)
        carouselThumbnailTapInFlight = false
        monitorCarouselSearchStartedAt = 0L
        monitorCarouselSearchHandoffStarted = false
        handler.removeCallbacks(monitorCarouselSearchTimeoutRunnable)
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
        markFetchProgress()
        carouselThumbnailMatchUsed = false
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
        val roomSignals = listOf(
            "comment", "gift", "share", "send", "viewer", "live chat",
            "say something", "send a message", "likes", "follow"
        ).count { signal -> allText.contains(signal) }
        val liveLabelVisible = allText.contains("live")
        return roomSignals >= 2 || (liveLabelVisible && roomSignals >= 1)
    }

    private fun verifySavedLiveOrFallback(handle: String, attempt: Int = 0) {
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
            onMonitorNavigationLiveConfirmed("You're in $targetName's LIVE. Timers are still running.")
        } else if (monitorAutoOpenPending && attempt < 30 && isTikTokForeground()) {
            handler.postDelayed({ verifySavedLiveOrFallback(handle, attempt + 1) }, 500L)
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

        val screen = Rect()
        root.getBoundsInScreen(screen)
        val inboxLabels = findNodes(root) { node ->
            nodeText(node).equals("Inbox", ignoreCase = true)
        }
        // TikTok exposes an "Inbox" heading at the top of the Inbox page.
        // That heading is NOT a navigation control. If it is in the top
        // portion of the screen, we are already in the correct window:
        // continue to carousel scanning without clicking or tapping it.
        val inboxHeadingVisible = inboxLabels.any { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            bounds.width() > 0 && bounds.height() > 0 &&
                bounds.centerY() <= screen.top + (screen.height() * 0.30f).toInt()
        }
        if (inboxHeadingVisible) {
            if (monitorAutoOpenPending) {
                // Monitor must search for its exact alarm target even if a stale
                // Fetch-running flag is still present during the handoff.
                toast("Inbox opened. Monitor is locating $targetName…")
                handler.postDelayed({
                    if (monitorAutoOpenPending && step == Step.OPEN_INBOX) {
                        checkVisibleTargetBeforeRefresh()
                    }
                }, 350L)
            } else if (fetchRunning) {
                markFetchProgress()
                if (!fetchInboxRefreshStarted) {
                    fetchInboxRefreshStarted = true
                    toast("Inbox opened. Performing Monitor's downward swipe before Fetch scanning…")
                    handler.postDelayed({
                        if (fetchRunning && step == Step.OPEN_INBOX) {
                            startInboxRefresh {
                                if (fetchRunning && step == Step.OPEN_INBOX) {
                                    toast("Inbox refresh settled. Selecting the first visible LIVE stream…")
                                    fetchSelectFirstVisibleStream()
                                }
                            }
                        }
                    }, 350L)
                }
            } else {
                toast("Inbox window is already open; going straight to carousel scan")
                handler.postDelayed({ checkVisibleTargetBeforeRefresh() }, 350L)
            }
            return
        }

        // Only use the actual bottom navigation Inbox tab when the Inbox
        // heading is absent. Never click a top-of-screen Inbox text node.
        val inboxTab = inboxLabels.firstOrNull { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            bounds.width() > 0 && bounds.height() > 0 &&
                bounds.centerY() >= screen.top + (screen.height() * 0.65f).toInt()
        }
        if (inboxTab != null && clickNodeOrParent(inboxTab)) {
            markFetchProgress()
            toast("Opened TikTok's Inbox tab; waiting for its carousel")
            handler.postDelayed({ openInbox(allowLoadWait, attempt + 1) }, 650L)
            return
        }

        if (attempt < if (allowLoadWait) 60 else 8) {
            // TikTok may still be changing screens after the initial Back,
            // or the bottom navigation may not yet be exposed to Accessibility.
            handler.postDelayed({ openInbox(allowLoadWait, attempt + 1) }, 300L)
        } else {
            fail("Couldn't reach TikTok's Inbox window without activating its heading")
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
        setCarouselThumbnailScanActive(true)
        val match = findInboxNameBounds(root)
        if (match != null) {
            setCarouselThumbnailScanActive(false)
            step = Step.VERIFY_LIVE
            toast("$targetName is already visible; confirming and opening it now…")
            if (!tapCarouselNameText()) {
                fail("Found $targetName before refresh, but couldn't tap its text inside the carousel selection box")
                return
            }
            handler.postDelayed({ verifyLiveOpened() }, 1800L)
            return
        }
        setCarouselThumbnailScanActive(false)
        toast("$targetName isn't visible yet; refreshing Inbox before the carousel search…")
        handler.postDelayed({ startInboxRefresh() }, 100L)
    }

    /**
     * Use a quick, short pull from the left-quarter swipe lane to expose the TikTok Inbox refresh indicator, then release.
     * Wait for an exposed refresh/progress indicator to appear and disappear.
     * If TikTok does not expose one to Accessibility, use the existing Wait Time
     * setting as a fallback rather than blocking navigation indefinitely.
     */
    private fun startInboxRefresh(onSettled: (() -> Unit)? = null) {
        if (step != Step.OPEN_INBOX) return
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground before Inbox refresh")
            return
        }

        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(metrics)
        val startX = metrics.widthPixels / 4
        val startY = metrics.heightPixels / 2
        val endY = (startY + (metrics.heightPixels * 0.18f).toInt())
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
        val pullStroke = GestureDescription.StrokeDescription(pullPath, 0L, 240L)
        val pullGesture = GestureDescription.Builder().addStroke(pullStroke).build()
        toast("Quick-pulling Inbox until the refresh indicator appears…")
        val accepted = dispatchGesture(pullGesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                refreshGestureCompleted = true
                handler.postDelayed({ pollInboxRefreshCompletion(onSettled) }, 100L)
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

    private fun pollInboxRefreshCompletion(onSettled: (() -> Unit)? = null) {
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
            toast("Inbox refresh completed; waiting for the carousel to settle…")
            waitForInboxCarouselSettled(onSettled = onSettled)
            return
        }

        val fallbackMs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .getInt("automation_wait_time_seconds", 3).coerceIn(1, 5) * 1000L
        if (!refreshIndicatorSeen && elapsed >= fallbackMs) {
            refreshObservationActive = false
            toast("Refresh indicator unavailable; allowing the carousel to settle…")
            waitForInboxCarouselSettled(onSettled = onSettled)
            return
        }

        if (refreshIndicatorSeen && elapsed >= 8000L) {
            refreshObservationActive = false
            fail("TikTok's refresh indicator did not clear; stopped before scanning a possibly refreshing carousel")
            return
        }

        handler.postDelayed({ pollInboxRefreshCompletion(onSettled) }, 100L)
    }

    /**
     * After pull-to-refresh completes, wait until the visible Inbox carousel
     * names stop changing before beginning the existing target scan/swipe loop.
     * Only the post-refresh handoff is delayed; matching and navigation stay unchanged.
     */
    private fun waitForInboxCarouselSettled(
        previousSignature: String = "",
        stableSamples: Int = 0,
        startedAt: Long = android.os.SystemClock.elapsedRealtime(),
        onSettled: (() -> Unit)? = null
    ) {
        if (step != Step.OPEN_INBOX) return
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground while the Inbox carousel was settling")
            return
        }

        val now = android.os.SystemClock.elapsedRealtime()
        val root = rootInActiveWindow
        val signature = if (root != null && root.packageName?.toString() == TIKTOK_PACKAGE) {
            carouselVisibleNameSignature(root)
        } else {
            ""
        }
        val elapsed = now - startedAt
        val nextStableSamples = if (signature.isNotBlank() && signature == previousSignature) {
            stableSamples + 1
        } else if (signature.isNotBlank()) {
            1
        } else {
            0
        }

        // Require a readable, unchanged carousel across several samples and
        // a minimum settling interval after refresh completion.
        if (elapsed >= 600L && nextStableSamples >= 3) {
            if (onSettled != null) {
                toast("Inbox carousel settled after refresh.")
                onSettled()
            } else {
                toast("Inbox carousel settled; scanning for $targetName…")
                scanInboxStreamList(0)
            }
            return
        }

        // Do not scan a carousel that is still changing or unreadable.
        // Stop safely rather than risk acting on thumbnails mid-reposition.
        if (elapsed >= 3000L) {
            fail("Inbox carousel didn't settle after refresh; stopped before scanning")
            return
        }

        handler.postDelayed({
            waitForInboxCarouselSettled(signature, nextStableSamples, startedAt, onSettled)
        }, 150L)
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
    private fun scanInboxStreamList(attempt: Int) {
        if (step != Step.OPEN_INBOX) return
        // Start the 25-second clock only once Monitor has reached the carousel
        // search phase. Fetch and manual navigation never use this timeout.
        if (monitorAutoOpenPending && monitorCarouselSearchStartedAt == 0L &&
            !monitorCarouselSearchHandoffStarted) {
            monitorCarouselSearchStartedAt = android.os.SystemClock.elapsedRealtime()
            handler.removeCallbacks(monitorCarouselSearchTimeoutRunnable)
            handler.postDelayed(monitorCarouselSearchTimeoutRunnable, MONITOR_CAROUSEL_SEARCH_TIMEOUT_MS + 1L)
        }
        if (!isTikTokForeground()) { fail("TikTok left the foreground while opening Inbox"); return }
        val root = rootInActiveWindow ?: run { fail("Couldn't read TikTok's Inbox LIVE carousel"); return }
        if (!hasCarouselTarget()) { fail("Set Settings > Targeting > Carousel Swipe Location before navigating"); return }
        setCarouselThumbnailScanActive(true)
        carouselThumbnailTapAllowedAt = android.os.SystemClock.elapsedRealtime()
        val match = findInboxNameBounds(root)
        if (match != null) {
            handler.removeCallbacks(monitorCarouselSearchTimeoutRunnable)
            monitorCarouselSearchStartedAt = 0L
            setCarouselThumbnailScanActive(false)
            step = Step.VERIFY_LIVE
            toast("Found creator name $targetName; tapping the text…")
            if (!tapCarouselNameText()) {
                fail("Found $targetName, but couldn't tap its text inside the carousel selection box")
                return
            }
            handler.postDelayed({ verifyLiveOpened() }, 1800L)
            return
        }
        // Keep searching until the carousel itself stops moving. A fixed
        // attempt cap can terminate early on creators farther along the row.
        val beforeSwipe = carouselVisibleNameSignature(root)
        softScanCandidateFound = false
        carouselThumbnailTapAllowedAt = android.os.SystemClock.elapsedRealtime()
        toast("Stream not visible; checking names and thumbnails during swipe (" + (attempt + 1) + ")…")
        swipeInboxCarouselLeft {
            if (step != Step.OPEN_INBOX) return@swipeInboxCarouselLeft
            if (softScanCandidateFound) {
                // Re-read text from the settled accessibility tree and give the
                // image matcher a fresh post-swipe frame before another swipe starts.
                softScanCandidateFound = false
                carouselThumbnailTapAllowedAt = android.os.SystemClock.elapsedRealtime()
                lastCarouselThumbnailFrameAt = 0L
                handler.postDelayed({
                    if (step == Step.OPEN_INBOX) scanInboxStreamList(attempt)
                }, 750L)
            } else {
                handler.postDelayed({
                    if (step != Step.OPEN_INBOX) return@postDelayed
                    val afterRoot = rootInActiveWindow
                    val afterSwipe = if (afterRoot == null) "" else carouselVisibleNameSignature(afterRoot)
                    if (beforeSwipe.isNotBlank() && afterSwipe == beforeSwipe) {
                        if (monitorAutoOpenPending && !automationCancelled) {
                            // Monitor's carousel search has positively reached
                            // its end. This exact terminal condition hands
                            // control back to Fetch; other navigation failures
                            // must never trigger an automatic Fetch restart.
                            fail("Monitor navigation reached the end of the LIVE carousel. Fetch is restarting.")
                            handler.postDelayed({
                                if (!automationCancelled && step == Step.IDLE && !fetchRunning) beginFetch()
                            }, 1200L)
                        } else {
                            fail("Reached the end of the LIVE carousel. $targetName wasn't found; stopped.")
                        }
                    } else {
                        scanInboxStreamList(attempt + 1)
                    }
                }, 450L)
            }
        }
    }

    private fun carouselVisibleNameSignature(root: AccessibilityNodeInfo): String {
        // Stream identity matching is anchored to the top quarter of TikTok's
        // visible screen and is deliberately independent of the swipe target box.
        val matchArea = carouselMatchRect(root) ?: return ""
        return findNodes(root) { node ->
            val label = nodeText(node)
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            node.isVisibleToUser && label.length >= 3 && Rect.intersects(bounds, matchArea)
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
        val holdStroke = GestureDescription.StrokeDescription(holdPath, 0L, 100L, true)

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
     * Return the fixed top-25% screen region used only for HUD-to-carousel
     * stream identity matching. This is independent of the saved swipe target.
     */
    private fun carouselMatchRect(root: AccessibilityNodeInfo): Rect? {
        val screenBounds = Rect()
        root.getBoundsInScreen(screenBounds)
        if (screenBounds.width() <= 0 || screenBounds.height() <= 0) return null
        val matchBottom = screenBounds.top + (screenBounds.height() * 0.25f).toInt()
        return Rect(screenBounds.left, screenBounds.top, screenBounds.right, matchBottom)
    }

    /**
     * Find the exact creator-name text in the fixed top-25% matching region.
     * Do not require or inspect thumbnail/image accessibility nodes.
     */
    private fun findInboxNameBounds(root: AccessibilityNodeInfo): Rect? {
        val wanted = normalize(targetName.removePrefix("@"))
        if (wanted.length < 3) return null
        val matchArea = carouselMatchRect(root) ?: return null

        fun visibleLabels(): List<Pair<String, Rect>> =
            findNodes(root) { node ->
                val label = normalize(nodeText(node).removePrefix("@"))
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                node.isVisibleToUser && label.isNotBlank() &&
                    bounds.width() > 0 && bounds.height() > 0 &&
                    Rect.intersects(bounds, matchArea)
            }.mapNotNull { node ->
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (!bounds.intersect(matchArea) || bounds.width() <= 0 || bounds.height() <= 0) null
                else normalize(nodeText(node).removePrefix("@")) to bounds
            }

        fun nearest(bounds: List<Rect>): Rect? =
            bounds.minByOrNull {
                kotlin.math.abs(it.centerX() - matchArea.centerX()) +
                    kotlin.math.abs(it.centerY() - matchArea.centerY())
            }

        val labels = visibleLabels()
        // Exact display-name matching always wins and retains its original behavior.
        val exact = labels.filter { it.first == wanted }.map { it.second }
        if (exact.isNotEmpty()) return nearest(exact)

        // If the display label differs, try the uniquely saved TikTok handle.
        val savedHandle = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .getString(identityPreferenceKey(targetName), "").orEmpty().removePrefix("@")
        val handleKey = normalize(savedHandle)
        if (handleKey.length >= 3) {
            val handleMatches = labels.filter { it.first == handleKey }
                .map { it.second }
                .distinctBy { listOf(it.left, it.top, it.right, it.bottom) }
            if (handleMatches.size == 1) return handleMatches.single()
        }

        // Secondary route: exact first eight normalized characters. Require one
        // unique visible label so similar creator names cannot cause an ambiguous tap.
        val wantedPrefix = wanted.take(8)
        if (wantedPrefix.length == 8) {
            val prefixMatches = labels.filter { it.first.length >= 8 && it.first.take(8) == wantedPrefix }
                .map { it.second }
                .distinctBy { listOf(it.left, it.top, it.right, it.bottom) }
            if (prefixMatches.size == 1) return prefixMatches.single()
        }

        // Fail closed on ambiguous or approximate OCR matches. The independent
        // HUD-thumbnail matcher remains the alternate identity route.
        return null
    }

    private fun isOneEditApart(first: String, second: String): Boolean {
        if (first == second || first.length < 5 || second.length < 5 ||
            kotlin.math.abs(first.length - second.length) > 1) return false
        var previous = IntArray(second.length + 1) { it }
        for (i in first.indices) {
            val current = IntArray(second.length + 1)
            current[0] = i + 1
            for (j in second.indices) {
                val cost = if (first[i] == second[j]) 0 else 1
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + cost)
            }
            previous = current
        }
        return previous[second.length] == 1
    }

    /**
     * Re-read the carousel immediately before tapping and tap only the exact
     * matched creator-name text clipped to the fixed top-25% matching region.
     */
    private fun tapCarouselNameText(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != TIKTOK_PACKAGE) return false
        val matchArea = carouselMatchRect(root) ?: return false
        val visibleTextBounds = findInboxNameBounds(root) ?: return false
        val tapX = visibleTextBounds.centerX()
        val tapY = visibleTextBounds.centerY()
        if (!matchArea.contains(tapX, tapY)) return false
        return tapScreenPoint(tapX, tapY)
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

    private fun verifyLiveOpened(attempt: Int = 0) {
        setCarouselThumbnailScanActive(false)
        carouselThumbnailTapInFlight = false
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground; couldn't confirm the LIVE opened")
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't confirm that $targetName's LIVE opened")
            return
        }
        val wantedName = normalize(targetName.removePrefix("@"))
        val savedHandle = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .getString(identityPreferenceKey(targetName), "").orEmpty().removePrefix("@")
        val wantedHandle = normalize(savedHandle)
        val screenBounds = Rect()
        root.getBoundsInScreen(screenBounds)
        val fullIdentityVisible = findNodes(root) { node ->
            if (!node.isVisibleToUser) false else {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val label = normalize(nodeText(node).removePrefix("@"))
                bounds.width() > 0 && bounds.height() > 0 &&
                    bounds.top <= screenBounds.top + (screenBounds.height() * 0.45f).toInt() &&
                    (label == wantedName || (wantedHandle.isNotBlank() && label == wantedHandle))
            }
        }.isNotEmpty()
        val thumbnailIdentityVerified = carouselThumbnailMatchUsed
        if (!fullIdentityVisible && !thumbnailIdentityVerified) {
            if (monitorAutoOpenPending && attempt < 30 && isTikTokForeground()) {
                if (attempt == 8) {
                    toast("LIVE opened, but the full creator identity hasn't been verified yet. Still checking…")
                }
                handler.postDelayed({ verifyLiveOpened(attempt + 1) }, 500L)
            } else {
                fail("A LIVE opened, but its full creator name or saved handle didn't match $targetName. No Monitor action was started.")
            }
            return
        }
        val labels = findNodes(root) { it.isVisibleToUser }.map { nodeText(it).lowercase() }
        val allText = labels.joinToString(" ")
        // Prefer visible room controls, but also accept the service's established
        // LIVE-room heuristic. TikTok sometimes omits controls from visible-node
        // enumeration even while rootInActiveWindow is already the LIVE room.
        val liveRoomSignals = listOf("comment", "gift", "share", "send", "viewer")
            .count { signal -> allText.contains(signal) }
        val establishedLiveRoomCheck = isInsideTikTokLive()
        if (liveRoomSignals >= 2 || establishedLiveRoomCheck) {
            android.util.Log.i(
                "GivvyMonitor",
                "LIVE verification passed; visibleSignals=$liveRoomSignals fallback=$establishedLiveRoomCheck attempt=$attempt"
            )
            android.util.Log.i(
                "GivvyMonitor",
                "Creator identity verified; exactTextOrHandle=$fullIdentityVisible thumbnailMatch=$thumbnailIdentityVerified target=$targetName"
            )
            carouselThumbnailMatchUsed = false
            onMonitorNavigationLiveConfirmed("Monitor verified the correct creator's LIVE. Waiting for the giveaway countdown…")
        } else if (monitorAutoOpenPending && attempt < 30 && isTikTokForeground()) {
            // Keep waiting for TikTok's accessibility tree to expose the room controls.
            if (attempt == 8) {
                toast("Monitor is on TikTok; still checking LIVE-room controls…")
            }
            handler.postDelayed({ verifyLiveOpened(attempt + 1) }, 500L)
        } else {
            android.util.Log.w(
                "GivvyMonitor",
                "LIVE verification failed; visibleSignals=$liveRoomSignals fallback=$establishedLiveRoomCheck"
            )
            fail("TikTok was opened, but Monitor couldn't verify the LIVE-room controls. Check the screen before continuing.")
        }
    }

    private fun onMonitorNavigationLiveConfirmed(message: String) {
        if (!monitorAutoOpenPending) {
            setMonitorGiveawayScanActive(false)
            step = Step.IDLE
            toast(message)
            return
        }
        step = Step.MONITOR_WAIT_TIMER
        markFetchProgress()
        setMonitorGiveawayScanActive(true)
        monitorTimerTapInProgress = false
        toast("$targetName's LIVE is open. Looking for the pink giveaway bag beside its countdown…")
        handler.removeCallbacks(monitorVerifyRunnable)
        handler.removeCallbacks(monitorTargetWatchRunnable)
        handler.postDelayed(monitorTargetWatchRunnable, 5000L)
        handler.post(monitorVerifyRunnable)
    }

    private fun handleMonitorTimerDetected(intent: Intent) {
        if (!monitorAutoOpenPending || step != Step.MONITOR_WAIT_TIMER ||
            monitorSendCommentConfirmed || monitorSendCommentAttempted ||
            monitorTimerTapInProgress || monitorGiveawayTapLocked) return
        if (!isTikTokForeground()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (monitorDeadlineElapsedRealtime > 0L && now >= monitorDeadlineElapsedRealtime) {
            finishMonitorAttempt("Monitor stopped: the HUD giveaway timer reached zero before the comment window opened.")
            return
        }
        if (now - monitorLastTimerTapAt < 900L) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != TIKTOK_PACKAGE) return

        val timerLeft = intent.getIntExtra(ScreenCaptureService.EXTRA_TIMER_LEFT, -1)
        val timerTop = intent.getIntExtra(ScreenCaptureService.EXTRA_TIMER_TOP, -1)
        val timerRight = intent.getIntExtra(ScreenCaptureService.EXTRA_TIMER_RIGHT, -1)
        val timerBottom = intent.getIntExtra(ScreenCaptureService.EXTRA_TIMER_BOTTOM, -1)
        val bagLeft = intent.getIntExtra(ScreenCaptureService.EXTRA_GIVEAWAY_BAG_LEFT, -1)
        val bagTop = intent.getIntExtra(ScreenCaptureService.EXTRA_GIVEAWAY_BAG_TOP, -1)
        val bagRight = intent.getIntExtra(ScreenCaptureService.EXTRA_GIVEAWAY_BAG_RIGHT, -1)
        val bagBottom = intent.getIntExtra(ScreenCaptureService.EXTRA_GIVEAWAY_BAG_BOTTOM, -1)
        if (timerLeft < 0 || timerTop < 0 || timerRight <= timerLeft || timerBottom <= timerTop ||
            bagLeft < 0 || bagTop < 0 || bagRight <= bagLeft || bagBottom <= bagTop) {
            if (!monitorCountdownDiagnosticShown) {
                monitorCountdownDiagnosticShown = true
                handler.removeCallbacks(monitorTargetWatchRunnable)
                toast("Monitor found a countdown but couldn't confirm the pink giveaway bag location. No tap sent.")
            }
            return
        }

        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return
        val captureWidth = intent.getIntExtra(ScreenCaptureService.EXTRA_CAPTURE_WIDTH, screen.width()).coerceAtLeast(1)
        val captureHeight = intent.getIntExtra(ScreenCaptureService.EXTRA_CAPTURE_HEIGHT, screen.height()).coerceAtLeast(1)
        val bagWidth = bagRight - bagLeft
        val bagHeight = bagBottom - bagTop
        // Reject oversized or implausibly placed pink regions before any gesture.
        if (bagWidth > captureWidth * 0.18f || bagHeight > captureHeight * 0.18f ||
            bagRight > captureWidth || bagBottom > captureHeight ||
            (bagTop + bagBottom) / 2f > captureHeight * 0.65f) return

        if (!monitorCountdownDiagnosticShown) {
            monitorCountdownDiagnosticShown = true
            handler.removeCallbacks(monitorTargetWatchRunnable)
            toast("Monitor positively identified the pink giveaway bag beside the countdown. Preparing bag tap…")
        }

        val tapX = screen.left + ((bagLeft + bagRight) * 0.5f / captureWidth) * screen.width()
        val tapY = screen.top + ((bagTop + bagBottom) * 0.5f / captureHeight) * screen.height()
        if (tapX < screen.left || tapX >= screen.right || tapY < screen.top || tapY >= screen.bottom) return

        android.util.Log.i("GivvyMonitor",
            "pinkBag=$bagLeft,$bagTop,$bagRight,$bagBottom timer=$timerLeft,$timerTop,$timerRight,$timerBottom " +
                "capture=${captureWidth}x${captureHeight} screen=$screen tap=$tapX,$tapY")
        val path = Path().apply { moveTo(tapX, tapY) }
        val tap = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 85L)).build()
        // Lock before dispatch: a repeated OCR frame must never toggle the
        // giveaway panel closed with a second bag tap.
        monitorGiveawayTapLocked = true
        monitorTimerTapInProgress = true
        monitorLastTimerTapAt = now
        if (!monitorTapDiagnosticShown) {
            monitorTapDiagnosticShown = true
            toast("Monitor is tapping the detected pink giveaway bag…")
        }
        val accepted = dispatchGesture(tap, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                monitorTimerTapInProgress = false
                monitorTimerTapAttempted = true
                markFetchProgress()
                // A completed Android gesture only proves the tap was dispatched.
                // It does not prove TikTok opened the giveaway window.
                monitorSendCommentCheckAfterElapsedRealtime =
                    android.os.SystemClock.elapsedRealtime() + 1400L
                android.util.Log.i("GivvyMonitor", "pink giveaway bag tap dispatched; waiting for positive Send comment window detection")
                toast("Pink giveaway bag tap sent. Confirming the Send comment window…")
                handler.removeCallbacks(monitorVerifyRunnable)
                handler.post(monitorVerifyRunnable)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                monitorTimerTapInProgress = false
                monitorTimerTapAttempted = false
                monitorGiveawayTapLocked = false
                monitorSendCommentCheckAfterElapsedRealtime = 0L
                android.util.Log.w("GivvyMonitor", "pink giveaway bag tap cancelled; Monitor will retry while the HUD entry remains active")
                toast("Pink giveaway bag tap was cancelled. Retrying while the HUD entry is active…")
            }
        }, handler)
        if (!accepted) {
            monitorTimerTapInProgress = false
            monitorTimerTapAttempted = false
            monitorGiveawayTapLocked = false
            monitorSendCommentCheckAfterElapsedRealtime = 0L
            android.util.Log.w("GivvyMonitor", "Android rejected pink giveaway bag tap; Monitor will retry")
            toast("Android rejected the pink giveaway bag tap. Retrying…")
        }
    }
    // TikTok can reject a giveaway entry when its remaining time is too short.
    // This terminal path stops Monitor, presses Back once, then restarts Fetch.
    private fun handleMonitorNotEnoughTime() {
        if (!monitorAutoOpenPending || monitorNotEnoughTimeTerminationHandled ||
            step != Step.MONITOR_WAIT_TIMER || !isTikTokForeground()) return

        // This notice is not the HUD-expiry signal. Monitor retains ownership and
        // keeps watching/retrying until the original HUD target deadline expires.
        monitorNotEnoughTimeTerminationHandled = true
        android.util.Log.i("GivvyMonitor", "TikTok displayed Not enough time to join; retaining Monitor ownership until HUD expiry")
        toast("TikTok says there may not be enough time. Monitor will keep watching until the HUD entry expires.")
    }

    private fun handleMonitorSendCommentDetected(intent: Intent) {
        if (!monitorAutoOpenPending || step != Step.MONITOR_WAIT_TIMER ||
            monitorSendCommentAttempted || monitorSendCommentInProgress ||
            !isTikTokForeground()) return

        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != TIKTOK_PACKAGE) return
        val left = intent.getIntExtra(ScreenCaptureService.EXTRA_TIMER_LEFT, -1)
        val top = intent.getIntExtra(ScreenCaptureService.EXTRA_TIMER_TOP, -1)
        val right = intent.getIntExtra(ScreenCaptureService.EXTRA_TIMER_RIGHT, -1)
        val bottom = intent.getIntExtra(ScreenCaptureService.EXTRA_TIMER_BOTTOM, -1)
        val captureWidth = intent.getIntExtra(ScreenCaptureService.EXTRA_CAPTURE_WIDTH, 0)
        val captureHeight = intent.getIntExtra(ScreenCaptureService.EXTRA_CAPTURE_HEIGHT, 0)
        if (left < 0 || top < 0 || right <= left || bottom <= top ||
            captureWidth <= 0 || captureHeight <= 0) return

        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return
        val tapX = screen.left + ((left + right) * 0.5f / captureWidth) * screen.width()
        val tapY = screen.top + ((top + bottom) * 0.5f / captureHeight) * screen.height()
        val bottomThirdTop = screen.top + (screen.height() * (2f / 3f)).toInt()
        if (tapX < screen.left || tapX >= screen.right ||
            tapY < bottomThirdTop || tapY >= screen.bottom) return

        // Count only a validated Send comment match, not repeated visual/OCR polling.
        markFetchProgress()

        // The visual OCR + red-bar + white-panel match is the positive result.
        // Only one tap is permitted for this giveaway window.
        monitorSendCommentAttempted = true
        monitorSendCommentInProgress = true
        monitorSendCommentCheckAfterElapsedRealtime = 0L
        handler.removeCallbacks(monitorVerifyRunnable)
        val path = Path().apply { moveTo(tapX, tapY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 90L))
            .build()
        android.util.Log.i(
            "GivvyMonitor",
            "Visual Send comment match bounds=$left,$top,$right,$bottom tap=$tapX,$tapY"
        )
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                monitorSendCommentInProgress = false
                confirmMonitorSendCommentSuccess()
                android.util.Log.i("GivvyMonitor", "Visual Send comment button tap completed")
                toast("Found the red Send comment bar and tapped it. Waiting for its HUD entry to clear.")
                startMonitorHudClearWatch()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                monitorSendCommentInProgress = false
                android.util.Log.w("GivvyMonitor", "Visual Send comment tap was cancelled; no retry")
                toast("Send comment tap was cancelled. No repeat tap will be sent.")
            }
        }, handler)
        if (!accepted) {
            monitorSendCommentInProgress = false
            android.util.Log.w("GivvyMonitor", "Android rejected visual Send comment tap; no retry")
            toast("Android rejected the Send comment tap. No repeat tap will be sent.")
        }
    }

    private fun startMonitorHudClearWatch() {
        if (!monitorAutoOpenPending || !monitorSendCommentConfirmed ||
            step != Step.MONITOR_WAIT_TIMER || monitorHudClearWatchActive || monitorHudHandoffPending) return
        monitorHudAbsentSinceElapsedRealtime = 0L
        monitorHudClearWatchActive = true
        handler.removeCallbacks(monitorHudClearWatchRunnable)
        android.util.Log.i("GivvyMonitor", "Waiting for HUD removal of ${normalize(targetName)} before Back/Fetch")
        handler.post(monitorHudClearWatchRunnable)
    }

    private fun retryMonitorPinkBagUntilWindow() {
        if (!monitorAutoOpenPending || monitorSendCommentConfirmed ||
            !monitorTimerTapAttempted || monitorSendCommentAttempted ||
            monitorSendCommentInProgress) return

        // No Send comment window was positively detected after the last tap.
        // Unlock only now, so the next confirmed bag/countdown frame can retry.
        monitorSendCommentCheckAfterElapsedRealtime = 0L
        monitorTimerTapAttempted = false
        monitorGiveawayTapLocked = false
        monitorLastTimerTapAt = 0L
        android.util.Log.i("GivvyMonitor", "Send comment window not detected after bag tap; resuming pink-bag scan until HUD expiry")
    }

    private fun confirmMonitorGiveawayWindow(root: AccessibilityNodeInfo) {
        if (!monitorAutoOpenPending || monitorSendCommentAttempted || monitorSendCommentInProgress) return
        val button = findMonitorSendCommentButton(root) ?: return
        val targetBounds = findMonitorSendCommentTapBounds(button, root)
        if (targetBounds == null) {
            toast("Monitor found Send comment, but couldn't get safe button bounds. No tap was sent.")
            return
        }

        // One submission attempt per giveaway. The coordinate fallback below is
        // part of this same attempt and can run only once.
        monitorSendCommentAttempted = true
        monitorSendCommentInProgress = true
        // A positively identified Send comment button ends the five-second
        // missing-button window, regardless of which detection path found it.
        monitorSendCommentCheckAfterElapsedRealtime = 0L
        handler.removeCallbacks(monitorVerifyRunnable)
        val accessibilityAccepted = performMonitorSendCommentAccessibilityClick(button, root)
        android.util.Log.i(
            "GivvyMonitor",
            "Send comment accessibility click accepted=$accessibilityAccepted bounds=$targetBounds"
        )
        toast(
            if (accessibilityAccepted) {
                "Monitor sent the Send comment accessibility click. Verifying…"
            } else {
                "Monitor couldn't activate Send comment through Accessibility. Checking one safe fallback…"
            }
        )
        handler.postDelayed({
            if (!monitorAutoOpenPending || !monitorSendCommentInProgress) return@postDelayed
            val freshRoot = rootInActiveWindow
            if (freshRoot == null || freshRoot.packageName?.toString() != TIKTOK_PACKAGE) {
                monitorSendCommentInProgress = false
                toast("Monitor couldn't verify Send comment because TikTok's screen was no longer available. No repeat tap.")
                return@postDelayed
            }
            val currentButton = findMonitorSendCommentButton(freshRoot)
            if (currentButton == null) {
                monitorSendCommentInProgress = false
                confirmMonitorSendCommentSuccess()
                android.util.Log.i("GivvyMonitor", "Send comment button disappeared after Accessibility action")
                toast("Monitor confirmed Send comment was activated.")
                return@postDelayed
            }
            if (!currentButton.isEnabled) {
                monitorSendCommentInProgress = false
                android.util.Log.i("GivvyMonitor", "Send comment button became disabled; fallback suppressed")
                toast("Send comment changed state after the Accessibility click. No fallback tap was sent.")
                return@postDelayed
            }
            // Only use coordinate fallback if the same button remains visible and enabled.
            // Re-find its current bounds immediately before the one allowed fallback.
            dispatchMonitorSendCommentFallback(freshRoot)
        }, if (accessibilityAccepted) 550L else 180L)
    }

    private fun monitorAccessibilitySubtreeLabel(node: AccessibilityNodeInfo): String {
        val labels = mutableListOf<String>()
        val ownLabels = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString(),
            node.hintText?.toString()
        ).filter { it.isNotBlank() }
        labels.addAll(ownLabels)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            labels.add(monitorAccessibilitySubtreeLabel(child))
        }
        return labels.joinToString(" ")
    }

    private fun isMonitorSendCommentLabel(node: AccessibilityNodeInfo): Boolean {
        val label = normalize(monitorAccessibilitySubtreeLabel(node))
        return label.contains("send") && label.contains("comment")
    }

    private fun findMonitorSendCommentButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return null
        return findNodes(root) { node ->
            if (!node.isVisibleToUser || !isMonitorSendCommentLabel(node)) return@findNodes false
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            isSafeMonitorSendCommentBounds(bounds, screen)
        }.firstOrNull()
    }

    private fun isSafeMonitorSendCommentBounds(bounds: Rect, screen: Rect): Boolean {
        if (bounds.width() <= 0 || bounds.height() <= 0) return false
        val area = bounds.width().toLong() * bounds.height().toLong()
        val screenArea = screen.width().toLong() * screen.height().toLong()
        val bottomThirdTop = screen.top + (screen.height() * (2f / 3f)).toInt()
        return screenArea > 0L && area < screenArea * 0.18 &&
            bounds.left >= screen.left && bounds.right <= screen.right &&
            bounds.top >= screen.top && bounds.bottom <= screen.bottom &&
            bounds.centerY() >= bottomThirdTop
    }

    private fun findMonitorSendCommentTapBounds(
        button: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo
    ): Rect? {
        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return null
        var current: AccessibilityNodeInfo? = button
        var fallback: Rect? = null
        repeat(7) {
            val candidate = current ?: return@repeat
            val bounds = Rect()
            candidate.getBoundsInScreen(bounds)
            if (candidate.isVisibleToUser && isSafeMonitorSendCommentBounds(bounds, screen)) {
                if (fallback == null) fallback = Rect(bounds)
                if (candidate.isClickable) return Rect(bounds)
            }
            current = candidate.parent
        }
        return fallback
    }

    private fun performMonitorSendCommentAccessibilityClick(
        button: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo
    ): Boolean {
        val screen = Rect()
        root.getBoundsInScreen(screen)
        var current: AccessibilityNodeInfo? = button
        repeat(7) {
            val candidate = current ?: return@repeat
            val bounds = Rect()
            candidate.getBoundsInScreen(bounds)
            if (candidate.isVisibleToUser && candidate.isEnabled &&
                candidate.isClickable && isSafeMonitorSendCommentBounds(bounds, screen) &&
                candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = candidate.parent
        }
        return false
    }

    private fun dispatchMonitorSendCommentFallback(root: AccessibilityNodeInfo) {
        if (!monitorAutoOpenPending || !monitorSendCommentInProgress) return
        if (!isMonitorCommentWindowVisible(root)) {
            monitorSendCommentInProgress = false
            confirmMonitorSendCommentSuccess()
            toast("Monitor confirmed the Send comment button is no longer visible.")
            return
        }
        val button = findMonitorSendCommentButton(root)
        if (button == null || !button.isEnabled) {
            monitorSendCommentInProgress = false
            toast("Send comment is no longer enabled. No coordinate tap was sent.")
            return
        }
        val bounds = findMonitorSendCommentTapBounds(button, root)
        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (bounds == null || !isSafeMonitorSendCommentBounds(bounds, screen)) {
            monitorSendCommentInProgress = false
            toast("Monitor couldn't get safe, current Send comment bounds. No coordinate tap was sent.")
            return
        }
        val tapX = bounds.exactCenterX()
        val tapY = bounds.exactCenterY()
        android.util.Log.i("GivvyMonitor", "Send comment coordinate fallback bounds=$bounds tap=$tapX,$tapY")
        val path = Path().apply { moveTo(tapX, tapY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 85L))
            .build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                handler.postDelayed({
                    if (!monitorAutoOpenPending || !monitorSendCommentInProgress) return@postDelayed
                    val verifyRoot = rootInActiveWindow
                    val stillVisible = verifyRoot != null &&
                        verifyRoot.packageName?.toString() == TIKTOK_PACKAGE &&
                        isMonitorCommentWindowVisible(verifyRoot)
                    monitorSendCommentInProgress = false
                    if (!stillVisible) {
                        confirmMonitorSendCommentSuccess()
                        android.util.Log.i("GivvyMonitor", "Send comment coordinate fallback verified")
                        toast("Monitor confirmed Send comment was activated by the fallback tap.")
                    } else {
                        android.util.Log.w("GivvyMonitor", "Send comment fallback completed but button remained visible; no retry")
                        toast("Monitor sent one fallback tap, but TikTok did not confirm activation. No repeat tap; Monitor will continue watching.")
                    }
                }, 450L)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                monitorSendCommentInProgress = false
                android.util.Log.w("GivvyMonitor", "Send comment coordinate fallback was cancelled")
                toast("Monitor's one fallback tap was cancelled. No repeat tap; Monitor will continue watching.")
            }
        }, handler)
        if (!accepted) {
            monitorSendCommentInProgress = false
            android.util.Log.w("GivvyMonitor", "Android rejected Send comment coordinate fallback")
            toast("Android rejected Monitor's one fallback tap. No repeat tap; Monitor will continue watching.")
        }
    }

    private fun isMonitorCommentWindowVisible(root: AccessibilityNodeInfo): Boolean {
        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return false
        return findNodes(root) { node ->
            if (!node.isVisibleToUser || !isMonitorSendCommentLabel(node)) return@findNodes false
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            isSafeMonitorSendCommentBounds(bounds, screen)
        }.isNotEmpty()
    }

    private fun finishMonitorAttempt(message: String) {
        setMonitorGiveawayScanActive(false)
        handler.removeCallbacks(monitorVerifyRunnable)
        handler.removeCallbacks(monitorTargetWatchRunnable)
        handler.removeCallbacks(monitorHudClearWatchRunnable)
        monitorHudClearWatchActive = false
        monitorAutoOpenPending = false
        monitorSendCommentConfirmed = false
        monitorSendCommentCheckAfterElapsedRealtime = 0L
        monitorTimerTapInProgress = false
        monitorDeadlineElapsedRealtime = 0L
        monitorLastTimerTapAt = 0L
        monitorTimerTapAttempted = false
        monitorGiveawayTapLocked = false
        monitorSendCommentAttempted = false
        monitorSendCommentInProgress = false
        step = Step.IDLE
        toast("$message Returning to Fetch…")
        if (dispatchNextPendingMonitorAlarmIfEligible()) return

        if (!isTikTokForeground()) {
            android.util.Log.w("GivvyMonitor", "HUD target expired, but TikTok is not foreground; Fetch handoff deferred")
            toast("HUD entry expired. Open TikTok to resume Fetch.")
            return
        }
        if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
            android.util.Log.w("GivvyMonitor", "Back failed after HUD target expiry; Fetch was not restarted")
            toast("HUD entry expired, but Goblin couldn't press Back. Fetch was not restarted.")
            return
        }
        handler.postDelayed({
            if (!automationCancelled && step == Step.IDLE && !fetchRunning && isTikTokForeground()) {
                beginFetch()
            }
        }, 1000L)
    }

    private fun confirmMonitorSendCommentSuccess() {
        monitorSendCommentConfirmed = true
        if (monitorStatsCounted) return
        monitorStatsCounted = true
        val prefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
        val lifetime = prefs.getInt("stats_lifetime_entered", 0).coerceAtLeast(0)
        val runActive = prefs.getBoolean("stats_run_active", false)
        val edit = prefs.edit().putInt("stats_lifetime_entered", lifetime + 1)
        if (runActive) edit.putInt("stats_run_entered", prefs.getInt("stats_run_entered", 0).coerceAtLeast(0) + 1)
        edit.apply()
        sendBroadcast(Intent(ACTION_STATS_UPDATED).setPackage(packageName))
        android.util.Log.i("GivvyStats", "Confirmed Send comment counted; lifetime=${lifetime + 1}, runActive=$runActive")
    }

    private fun beginStatsRunIfNeeded() {
        val prefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("stats_run_active", false)) {
            // Recover the start marker if an older active run predates duration tracking.
            if (prefs.getLong("stats_run_started_at_wall_ms", 0L) <= 0L) {
                prefs.edit().putLong("stats_run_started_at_wall_ms", System.currentTimeMillis()).apply()
            }
            return
        }
        prefs.edit()
            .putInt("stats_run_entered", 0)
            .putLong("stats_run_elapsed_ms", 0L)
            .putLong("stats_run_started_at_wall_ms", System.currentTimeMillis())
            .putBoolean("stats_run_active", true)
            .apply()
        sendBroadcast(Intent(ACTION_STATS_UPDATED).setPackage(packageName))
    }

    private fun endStatsRun() {
        val prefs = getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("stats_run_active", false)) return
        val startedAt = prefs.getLong("stats_run_started_at_wall_ms", 0L)
        val previousElapsed = prefs.getLong("stats_run_elapsed_ms", 0L).coerceAtLeast(0L)
        val currentElapsed = if (startedAt > 0L) {
            (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        } else 0L
        prefs.edit()
            .putLong("stats_run_elapsed_ms", previousElapsed + currentElapsed)
            .putLong("stats_run_started_at_wall_ms", 0L)
            .putBoolean("stats_run_active", false)
            .apply()
        sendBroadcast(Intent(ACTION_STATS_UPDATED).setPackage(packageName))
    }

    private fun setMonitorGiveawayScanActive(active: Boolean) {
        getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("monitor_giveaway_scan_active", active)
            .apply()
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
        setCarouselThumbnailScanActive(false)
        carouselThumbnailTapInFlight = false
        cancelFetchHudDuplicateWatch()
        cancelFetchTimerTimeout()
        stopFetchGiveawayAnimationObservation()
        fetchRunning = false
        publishFetchState(false)
        fetchedStreamNames.clear()
        step = Step.IDLE
        monitorAutoOpenPending = false
        setMonitorGiveawayScanActive(false)
        monitorSendCommentConfirmed = false
        monitorTimerTapInProgress = false
        monitorDeadlineElapsedRealtime = 0L
        monitorLastTimerTapAt = 0L
        monitorTimerTapAttempted = false
        monitorGiveawayTapLocked = false
        monitorCountdownDiagnosticShown = false
        monitorTapDiagnosticShown = false
        handler.removeCallbacks(monitorVerifyRunnable)
        handler.removeCallbacks(monitorTargetWatchRunnable)
        softScanPollingActive = false
        handler.removeCallbacks(softScanPollRunnable)
        softScanCandidateFound = false
        refreshObservationActive = false
        refreshGestureCompleted = false
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        handler.removeCallbacksAndMessages(null)
        toast(message)
        if (dispatchNextPendingMonitorAlarmIfEligible()) return
    }

    private fun toast(message: String) {
        handler.post {
            GoblinNotice.show(applicationContext, message, Toast.LENGTH_LONG)
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (fetchRunning && event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            stopFetch("Fetch cancelled by Back. TikTok is staying on the current screen; HUD entries are preserved.")
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && step != Step.IDLE) {
            setCarouselThumbnailScanActive(false)
            carouselThumbnailTapInFlight = false
            handler.removeCallbacksAndMessages(null)
            softScanPollingActive = false
            softScanCandidateFound = false
            refreshObservationActive = false
            refreshGestureCompleted = false
            coldLaunchPending = false
            coldLaunchHandoffStarted = false
            step = Step.IDLE
            monitorAutoOpenPending = false
            pendingMonitorAlarms.clear()
            setMonitorGiveawayScanActive(false)
            monitorSendCommentConfirmed = false
            monitorTimerTapInProgress = false
            monitorDeadlineElapsedRealtime = 0L
            monitorLastTimerTapAt = 0L
            monitorTimerTapAttempted = false
            monitorGiveawayTapLocked = false
            handler.removeCallbacks(monitorVerifyRunnable)
            toast("Goblin sequence cancelled by Back")
            return true
        }
        return super.onKeyEvent(event)
    }

    private fun containsRecommendedBannerText(value: String): Boolean {
        // TikTok may render this notice with or without the word "LIVE".
        // Keep the identifying phrase/order, but do not require that optional word.
        val normalized = normalize(value)
        return normalized.contains("watchrecommended") && normalized.contains("stream")
    }

    private fun hasRecommendedLiveBanner(root: AccessibilityNodeInfo): Boolean {
        // The end-of-feed message is a top-of-screen banner. Restrict the
        // accessibility check to the same upper 30% used by the OCR detector.
        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return false
        val labels = findNodes(root) { node ->
            if (!node.isVisibleToUser) return@findNodes false
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            bounds.width() > 0 && bounds.height() > 0 &&
                bounds.top <= screen.top + (screen.height() * 0.55f).toInt()
        }.joinToString(" ") { node ->
            listOfNotNull(node.text?.toString(), node.contentDescription?.toString(),
                node.hintText?.toString()).joinToString(" ")
        }
        return containsRecommendedBannerText(labels)
    }

    private val fetchBannerWatchRunnable = object : Runnable {
        override fun run() {
            if (!fetchRunning) return
            val root = rootInActiveWindow
            if (root != null && root.packageName?.toString() == TIKTOK_PACKAGE &&
                hasRecommendedLiveBanner(root)) {
                restartFetchFromBeginning("TikTok's recommended LIVE streams end-of-list message appeared.")
                return
            }
            handler.postDelayed(this, 300L)
        }
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        // Only a specific TikTok top-of-screen end-of-feed banner may
        // trigger this restart. Generic accessibility event text is not enough.
        if (fetchRunning && event?.packageName?.toString() == TIKTOK_PACKAGE) {
            // Some TikTok builds expose the banner text on the accessibility
            // event before it is available in the current window tree.
            val eventText = event.text?.joinToString(" ").orEmpty() +
                " " + event.contentDescription?.toString().orEmpty()
            val root = rootInActiveWindow
            if (containsRecommendedBannerText(eventText) ||
                (root != null && root.packageName?.toString() == TIKTOK_PACKAGE &&
                    hasRecommendedLiveBanner(root))) {
                android.util.Log.i("GivvyFetch", "Recognized recommended-streams end-of-row notice")
                restartFetchFromBeginning("TikTok's recommended LIVE streams end-of-list message appeared.")
                return
            }
        }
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
        // Quietly capture an exposed @handle while the user browses TikTok.
        captureVisibleIdentity()
    }

    override fun onInterrupt() {
        stopFetchGiveawayAnimationObservation()
        cancelFetchHudDuplicateWatch()
        handler.removeCallbacksAndMessages(null)
        softScanPollingActive = false
        softScanCandidateFound = false
        refreshObservationActive = false
        refreshGestureCompleted = false
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        fetchRunning = false
        fetchWatchdogLastProgressAt = 0L
        handler.removeCallbacks(fetchWatchdogRunnable)
        publishFetchState(false)
        monitorAutoOpenPending = false
        setMonitorGiveawayScanActive(false)
        monitorSendCommentConfirmed = false
        monitorGiveawayTapLocked = false
        handler.removeCallbacks(monitorVerifyRunnable)
        step = Step.IDLE
    }

    override fun onDestroy() {
        stopFetchGiveawayAnimationObservation()
        cancelFetchHudDuplicateWatch()
        isConnected = false
        fetchRunning = false
        fetchWatchdogLastProgressAt = 0L
        handler.removeCallbacks(fetchWatchdogRunnable)
        publishFetchState(false)
        getSharedPreferences("overlay_settings", Context.MODE_PRIVATE).edit().putBoolean("tiktok_live_active", false).apply()
        try { unregisterReceiver(requestReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(identityReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(fetchControlReceiver) } catch (_: Exception) {}
        setCarouselThumbnailScanActive(false)
        carouselThumbnailTapInFlight = false
        handler.removeCallbacksAndMessages(null)
        softScanPollingActive = false
        softScanCandidateFound = false
        refreshObservationActive = false
        refreshGestureCompleted = false
        coldLaunchPending = false
        coldLaunchHandoffStarted = false
        monitorAutoOpenPending = false
        setMonitorGiveawayScanActive(false)
        monitorGiveawayTapLocked = false
        handler.removeCallbacks(monitorVerifyRunnable)
        super.onDestroy()
    }

    companion object {
        @Volatile
        var isConnected: Boolean = false
            private set

        const val ACTION_NAVIGATE = "com.cgparanoia.giveawaytracker.NAVIGATE_TIKTOK_STREAM"
        const val ACTION_FETCH_START = "com.cgparanoia.giveawaytracker.START_FETCH_AUTOMATION"
        const val ACTION_FETCH_STOP = "com.cgparanoia.giveawaytracker.STOP_FETCH_AUTOMATION"
        const val ACTION_CANCEL_AUTOMATIONS = "com.cgparanoia.giveawaytracker.CANCEL_ALL_AUTOMATIONS"
        const val ACTION_FETCH_THRESHOLD_ALERT = "com.cgparanoia.giveawaytracker.FETCH_THRESHOLD_ALERT"
        const val EXTRA_FETCH_THRESHOLD_STREAM_NAME = "fetch_threshold_stream_name"
        const val EXTRA_FETCH_THRESHOLD_DEADLINE = "fetch_threshold_deadline_elapsed_realtime"
        const val ACTION_FETCH_STATE_CHANGED = "com.cgparanoia.giveawaytracker.FETCH_STATE_CHANGED"
        const val ACTION_STATS_UPDATED = "com.cgparanoia.giveawaytracker.STATS_UPDATED"
        const val EXTRA_FETCH_RUNNING = "fetch_running"
        const val ACTION_FETCH_STREAM_ADDED = "com.cgparanoia.giveawaytracker.FETCH_STREAM_ADDED_TO_HUD"
        const val EXTRA_FETCH_STREAM_NAME = "fetch_stream_name"
        const val EXTRA_FETCH_STREAM_ALREADY_PRESENT = "fetch_stream_already_present"
        const val ACTION_FETCH_RECOMMENDED_LIVE_BANNER = "com.cgparanoia.giveawaytracker.FETCH_RECOMMENDED_LIVE_BANNER"
        const val ACTION_CAPTURE_IDENTITY = "com.cgparanoia.giveawaytracker.CAPTURE_STREAM_IDENTITY"
        const val EXTRA_NAME = "stream_name"
        const val EXTRA_MONITOR_AUTO_OPEN = "monitor_auto_open_giveaway"
        const val EXTRA_MONITOR_DEADLINE_ELAPSED_REALTIME = "monitor_deadline_elapsed_realtime"
        const val ACTION_HUD_TIMER_EXPIRED = "com.cgparanoia.giveawaytracker.HUD_TIMER_EXPIRED"
        const val EXTRA_HUD_EXPIRED_STREAM_NAME = "hud_expired_stream_name"
        private const val MONITOR_CAROUSEL_SEARCH_TIMEOUT_MS = 25_000L
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
    }
}
