package com.cgparanoia.giveawaytracker

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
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
        handler.removeCallbacksAndMessages(null)
        targetName = name.replace(Regex("[.…]+\\s*$"), "").trim()
        if (targetName.isBlank()) { fail("The stream name only contained an ellipsis"); return }
        // Experimental build deliberately bypasses saved LIVE links and search.
        // Always return to Inbox and locate the stream in the top LIVE carousel.
        step = Step.OPEN_INBOX
        toast("Returning to TikTok Inbox to find $targetName…")
        if (!performGlobalAction(GLOBAL_ACTION_BACK)) {
            fail("Android wouldn't perform Back before opening TikTok Inbox")
            return
        }
        handler.postDelayed({ openInbox() }, 850L)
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

    private fun openInbox() {
        if (!isTikTokForeground()) {
            fail("TikTok isn't in the foreground. Open TikTok and try again.")
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't read TikTok's screen")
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
            handler.postDelayed({ scanInboxStreamList(0) }, 4000L)
        } else if (inboxNodes.isNotEmpty()) {
            toast("Inbox is already selected; looking for the LIVE stream list")
            handler.postDelayed({ scanInboxStreamList(0) }, 4000L)
        } else {
            fail("Couldn't find TikTok's Inbox page")
        }
    }

    /**
     * Experimental route: use TikTok\'s visible Inbox LIVE list rather than
     * search/deep links. A candidate must match the requested creator name
     * and have an image/thumbnail node in the same row before it can be tapped.
     */
    private fun scanInboxStreamList(attempt: Int) {
        if (step != Step.OPEN_INBOX) return
        if (!isTikTokForeground()) { fail("TikTok left the foreground while opening Inbox"); return }
        val root = rootInActiveWindow ?: run { fail("Couldn't read TikTok's Inbox LIVE carousel"); return }
        if (!hasCarouselTarget()) { fail("Set Settings > Targeting > Carousel Swipe Location before navigating"); return }
        val match = findInboxThumbnailCenter(root)
        if (match != null) {
            step = Step.VERIFY_LIVE
            toast("Matched $targetName; tapping the center of its circular thumbnail…")
            if (!tapScreenPoint(match.centerX(), match.centerY())) {
                fail("Matched $targetName, but Android rejected the thumbnail-center tap")
                return
            }
            handler.postDelayed({ verifyLiveOpened() }, 1800L)
            return
        }
        if (attempt >= 30) {
            fail("Stopped after 30 carousel checks without finding $targetName")
            return
        }
        val beforeSwipe = carouselVisibleNameSignature(root)
        toast("Stream not visible; checking after swipe (" + (attempt + 1) + "/30)…")
        swipeInboxCarouselLeft {
            if (step != Step.OPEN_INBOX) return@swipeInboxCarouselLeft
            handler.postDelayed({
                if (step != Step.OPEN_INBOX) return@postDelayed
                val afterRoot = rootInActiveWindow
                val afterSwipe = if (afterRoot == null) "" else carouselVisibleNameSignature(afterRoot)
                if (beforeSwipe.isNotBlank() && afterSwipe == beforeSwipe) {
                    fail("Reached the end of the LIVE carousel. $targetName wasn't found; stopped.")
                } else {
                    scanInboxStreamList(attempt + 1)
                }
            }, 550L)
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
        // Keep the proven 375ms drag speed, but shorten travel by 20%.
        // Previous travel was 84% of the target width; new travel is 67.2%.
        val startX = target.left + (target.width() * 0.836f).toInt()
        val endX = target.left + (target.width() * 0.164f).toInt()
        val holdStart = startX.toFloat()
        val holdPath = Path().apply {
            moveTo(holdStart, y.toFloat())
            lineTo(holdStart + 2f, y.toFloat())
        }
        val holdStroke = GestureDescription.StrokeDescription(holdPath, 0L, 300L, true)

        // Android requires a continuing stroke to be dispatched in a SECOND
        // gesture. Combining the original stroke and its continuation in one
        // builder can be rejected or behave inconsistently on devices.
        val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
        toast("Swipe test: holding at carousel target…")
        val accepted = dispatchGesture(holdGesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                val dragPath = Path().apply {
                    moveTo(holdStart + 2f, y.toFloat())
                    lineTo(endX.toFloat(), y.toFloat())
                }
                val dragStroke = holdStroke.continueStroke(dragPath, 0L, 375L, false)
                val dragGesture = GestureDescription.Builder().addStroke(dragStroke).build()
                toast("Swipe test: hold accepted; dragging left…")
                val dragAccepted = dispatchGesture(dragGesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        toast("Swipe test: Android completed the left drag")
                        handler.postDelayed(onComplete, 800L)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        fail("Android cancelled the carousel drag after the hold")
                    }
                }, handler)
                if (!dragAccepted) {
                    fail("Android rejected the carousel drag after the hold")
                }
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
    private fun findInboxThumbnailCenter(root: AccessibilityNodeInfo): Rect? {
        val wanted = normalize(targetName)
        if (wanted.length < 3) return null
        val target = carouselTargetRect(root) ?: return null
        val nameNodes = findNodes(root) { node ->
            val label = normalize(nodeText(node).removePrefix("@"))
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            label == wanted && bounds.width() > 0 && bounds.height() > 0 &&
                Rect.intersects(bounds, target)
        }
        val imageNodes = findNodes(root) { node ->
            val className = node.className?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty().lowercase()
            val isImage = className.contains("Image", true) ||
                description.contains("thumbnail") || description.contains("avatar") ||
                description.contains("cover")
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            isImage && bounds.width() >= 24 && bounds.height() >= 24 &&
                Rect.intersects(bounds, target)
        }
        for (nameNode in nameNodes) {
            val nameBounds = Rect()
            nameNode.getBoundsInScreen(nameBounds)
            val candidates = imageNodes.mapNotNull { imageNode ->
                val imageBounds = Rect()
                imageNode.getBoundsInScreen(imageBounds)
                val horizontalGap = kotlin.math.abs(imageBounds.centerX() - nameBounds.centerX())
                val verticalGap = nameBounds.top - imageBounds.bottom
                val aligned = horizontalGap <= maxOf(imageBounds.width(), target.width() / 8)
                // Creator text sits immediately below its own circular thumbnail.
                if (imageBounds.centerY() < nameBounds.centerY() &&
                    verticalGap >= -nameBounds.height() / 2 &&
                    verticalGap <= target.height() * 0.65f && aligned) {
                    imageBounds
                } else null
            }.sortedBy { imageBounds ->
                kotlin.math.abs(imageBounds.centerX() - nameBounds.centerX()) * 2 +
                    kotlin.math.abs(nameBounds.top - imageBounds.bottom)
            }
            val selected = candidates.firstOrNull()
            if (selected != null) return selected
        }
        return null
    }

    /** Dispatch a short physical tap at the center of the matched thumbnail. */
    private fun tapScreenPoint(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 90L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                toast("Thumbnail-center tap completed; checking that $targetName opened…")
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                fail("Android cancelled the thumbnail-center tap for $targetName")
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
            step = Step.IDLE
            toast("Goblin sequence cancelled by Back")
            return true
        }
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        // Quietly capture an exposed @handle while the user browses TikTok.
        captureVisibleIdentity()
    }

    override fun onInterrupt() {
        handler.removeCallbacksAndMessages(null)
        step = Step.IDLE
    }

    override fun onDestroy() {
        isConnected = false
        try { unregisterReceiver(requestReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(identityReceiver) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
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
