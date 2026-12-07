package com.cgparanoia.giveawaytracker

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

class TikTokNavigationService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var targetName = ""
    private var step = Step.IDLE

    private enum class Step { IDLE, OPEN_INBOX, OPEN_SEARCH, ENTER_QUERY, SELECT_RESULT }

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_NAVIGATE) return
            val name = intent.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
            if (name.isBlank()) {
                toast("No stream name is available")
                return
            }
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
        targetName = name
        step = Step.OPEN_INBOX
        toast("Finding $targetName in TikTok LIVE list…")
        // The user opened this Live from the Inbox LIVE creators row.
        // Back returns to that list; if it does not, we select Inbox below.
        performGlobalAction(GLOBAL_ACTION_BACK)
        handler.postDelayed({ openInbox() }, 850L)
    }

    private fun openInbox() {
        if (!isTikTokForeground()) {
            toast("TikTok isn't in the foreground. Open TikTok and try again.")
            step = Step.IDLE
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't read TikTok's screen")
            return
        }
        val inboxNodes = findNodes(root) { node ->
            nodeText(node).equals("Inbox", ignoreCase = true)
        }
        val inboxButton = inboxNodes.firstOrNull { it.isClickable }
        if (inboxButton != null) {
            clickNodeOrParent(inboxButton)
            handler.postDelayed({ openLiveSearch() }, 900L)
        } else if (inboxNodes.isNotEmpty()) {
            // A visible Inbox heading means Back already returned to the Inbox page.
            handler.postDelayed({ openLiveSearch() }, 650L)
        } else {
            fail("Couldn't find TikTok's Inbox page")
        }
    }

    private fun openLiveSearch() {
        if (!isTikTokForeground()) {
            fail("TikTok left the foreground")
            return
        }
        val root = rootInActiveWindow ?: run {
            fail("Couldn't read the Inbox")
            return
        }
        val searchNodes = findNodes(root) { node ->
            node.isClickable && nodeText(node).contains("search", ignoreCase = true)
        }
        // Prefer a control explicitly associated with LIVE creators. If TikTok
        // exposes only an unlabeled magnifier, use the first Search control.
        val search = searchNodes.firstOrNull {
            nodeText(it).contains("live", ignoreCase = true) ||
                nodeText(it).contains("creator", ignoreCase = true) ||
                nodeText(it).contains("following", ignoreCase = true)
        } ?: searchNodes.firstOrNull()
        if (search == null || !clickNodeOrParent(search)) {
            fail("Couldn't find the LIVE-list search control")
            return
        }
        step = Step.ENTER_QUERY
        handler.postDelayed({ enterSearchQuery() }, 700L)
    }

    private fun enterSearchQuery() {
        val root = rootInActiveWindow ?: run {
            fail("TikTok search didn't open")
            return
        }
        val field = findNodes(root) { node ->
            node.isEditable || node.className?.toString()?.contains("EditText", true) == true
        }.firstOrNull()
        if (field == null) {
            fail("Couldn't find the LIVE-list search field")
            return
        }
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetName)
        }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            fail("TikTok wouldn't accept the channel name")
            return
        }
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
                normalize(nodeText(node)) == wanted && nodeText(node).isNotBlank()
        }
        if (matches.isEmpty()) {
            fail("No exact match for $targetName in your LIVE list")
            return
        }
        // Tap the exact matching result only. Never choose a partial/fuzzy name.
        val selected = matches.firstOrNull { clickNodeOrParent(it) }
        if (selected == null) {
            fail("Found $targetName, but couldn't open it")
            return
        }
        step = Step.IDLE
        toast("Opening $targetName")
    }

    private fun isTikTokForeground(): Boolean {
        return rootInActiveWindow?.packageName?.toString() == TIKTOK_PACKAGE
    }

    private fun findNodes(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            if (predicate(node)) found.add(node)
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { child ->
                    visit(child)
                }
            }
        }
        visit(root)
        return found
    }

    private fun nodeText(node: AccessibilityNodeInfo): String {
        return sequenceOf(node.text, node.contentDescription, node.hintText)
            .filterNotNull()
            .firstOrNull { it.isNotBlank() }
            ?.toString()
            .orEmpty()
            .trim()
    }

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
