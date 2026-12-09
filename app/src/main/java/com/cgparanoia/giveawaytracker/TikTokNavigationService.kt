package com.cgparanoia.giveawaytracker

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

class TikTokNavigationService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var targetName = ""
    private var step = Step.IDLE

    private enum class Step { IDLE, OPEN_INBOX, OPEN_INBOX_SEARCH, ENTER_QUERY, SELECT_RESULT, OPEN_CREATOR_PROFILE, OPEN_LIVE, VERIFY_LIVE }

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_NAVIGATE) return
            val name = intent.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
            if (name.isBlank()) {
                toast("No stream name is available")
                return
            }
            toast("Navigation request received: $name")
            beginNavigation(name)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter(ACTION_NAVIGATE)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(requestReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(requestReceiver, filter)
        }
    }

    private fun beginNavigation(name: String) {
        handler.removeCallbacksAndMessages(null)
        targetName = name.replace(Regex("[.…]+\\s*$"), "").trim()
        if (targetName.isBlank()) { fail("The stream name only contained an ellipsis"); return }
        step = Step.OPEN_INBOX
        toast("Finding $targetName using TikTok Inbox search…")
        // The user opened this Live from the Inbox LIVE creators row.
        toast("Step 1/5: backing out of the current Live")
        val backed = performGlobalAction(GLOBAL_ACTION_BACK)
        if (!backed) {
            fail("Step 1 failed: Android wouldn't perform Back")
            return
        }
        handler.postDelayed({ openInbox() }, 850L)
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
            handler.postDelayed({ openInboxSearch() }, 900L)
        } else if (inboxNodes.isNotEmpty()) {
            toast("Step 3/5: Inbox is already selected")
            handler.postDelayed({ openInboxSearch() }, 650L)
        } else {
            fail("Couldn't find TikTok's Inbox page")
        }
    }

    /**
     * Use TikTok's main Inbox search bar, not the small LIVE-row search.
     */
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

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {
        // Navigation is driven by explicit overlay taps, not background screen monitoring.
    }

    override fun onInterrupt() {
        handler.removeCallbacksAndMessages(null)
        step = Step.IDLE
    }

    override fun onDestroy() {
        try { unregisterReceiver(requestReceiver) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val ACTION_NAVIGATE = "com.cgparanoia.giveawaytracker.NAVIGATE_TIKTOK_STREAM"
        const val EXTRA_NAME = "stream_name"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
    }
}
