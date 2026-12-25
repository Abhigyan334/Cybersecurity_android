package dev.ldah.harness.onboarding

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** Values read from the Settings pairing dialog. The code is never logged or audited. */
data class PairingDialogValues(val code: String, val host: String, val pairingPort: Int)

/** A host:port pair with its source, used for the connect step (D47.4). */
data class HostPort(val host: String, val port: Int)

/**
 * Accessibility-based UI driver for Settings (D47b, D49).
 *
 * Rules:
 * - exact-text matching only (never substring);
 * - find by text, walk up to the first clickable ancestor, ACTION_CLICK on it;
 * - dispatchGesture at the ancestor centre only when ACTION_CLICK is refused;
 * - toggle state is read from android:id/switch_widget and the click target is
 *   com.android.settings:id/switch_bar;
 * - the window tree is read fresh for every lookup; coordinates are never cached;
 * - RecyclerView lists are scrolled forward and re-read when a row is not in the tree.
 */
class AccessibilityUi(
    private val service: AccessibilityService,
    private val pb: Phrasebook,
) {
    fun root(): AccessibilityNodeInfo? = service.rootInActiveWindow

    fun activePackage(): String? = root()?.packageName?.toString()

    fun currentRootPackage(root: AccessibilityNodeInfo): String? = root.packageName?.toString()

    private fun norm(s: CharSequence?): String = (s ?: "").toString().replace(WS, " ").trim()

    /** Exact text match, optionally also on content-desc. Never substring. */
    fun findExact(root: AccessibilityNodeInfo, text: String, includeDesc: Boolean = true): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (norm(n.text) == text) return n
            if (includeDesc && norm(n.contentDescription) == text) return n
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                queue.add(child)
            }
        }
        return null
    }

    fun hasContentDesc(root: AccessibilityNodeInfo, desc: String): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (norm(n.contentDescription) == desc) return true
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                queue.add(child)
            }
        }
        return false
    }

    fun findById(root: AccessibilityNodeInfo, viewId: String): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (n.viewIdResourceName == viewId) return n
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                queue.add(child)
            }
        }
        return null
    }

    fun allTexts(root: AccessibilityNodeInfo): List<String> {
        val out = ArrayList<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            norm(n.text).takeIf { it.isNotEmpty() }?.let { out.add(it) }
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                queue.add(child)
            }
        }
        return out
    }

    private fun collectSubtree(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(node)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            out.add(n)
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                queue.add(child)
            }
        }
    }

    /** First clickable node on the path from [node] up to the root. */
    fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 12) {
            if (n.isClickable) return n
            n = n.parent
            depth++
        }
        return null
    }

    /** Click the first clickable ancestor. Gesture fallback only if ACTION_CLICK is refused. */
    fun click(node: AccessibilityNodeInfo): Boolean {
        val target = clickableAncestor(node) ?: node
        if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        return gestureClick(target)
    }

    fun clickById(viewId: String): Boolean {
        val root = root() ?: return false
        val node = findById(root, viewId) ?: return false
        return click(node)
    }

    private fun gestureClick(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return service.dispatchGesture(gesture, null, null)
    }

    private fun swipe(up: Boolean): Boolean {
        val dm = service.resources.displayMetrics
        val x = dm.widthPixels / 2f
        val y1 = if (up) dm.heightPixels * 0.75f else dm.heightPixels * 0.35f
        val y2 = if (up) dm.heightPixels * 0.35f else dm.heightPixels * 0.75f
        val path = Path().apply {
            moveTo(x, y1)
            lineTo(x, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 250))
            .build()
        return service.dispatchGesture(gesture, null, null)
    }

    /** Scroll the Settings RecyclerView forward; gesture swipe fallback if the action is refused. */
    fun scrollForward(): Boolean {
        val root = root() ?: return false
        val recycler = findById(root, pb.viewId(Phrasebook.ID_RECYCLER_VIEW))
        if (recycler != null && recycler.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            return true
        }
        return swipe(up = true)
    }

    /** Scroll the Settings RecyclerView backward; gesture swipe fallback if the action is refused. */
    fun scrollBackward(): Boolean {
        val root = root() ?: return false
        val recycler = findById(root, pb.viewId(Phrasebook.ID_RECYCLER_VIEW))
        if (recycler != null && recycler.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            return true
        }
        return swipe(up = false)
    }

    /** Brings the Settings list back to its first rows before a lookup. */
    fun scrollToTop(scrolls: Int = 5) {
        repeat(scrolls) {
            if (!scrollBackward()) return
            Thread.sleep(350)
        }
    }

    /**
     * Finds an exact label, scrolling the list forward and re-reading if it is not in the tree yet.
     * Also tries from the top of the list, because Settings can restore an old scroll position.
     * Text nodes are preferred over content-desc nodes so a switch label never shadows a row title.
     */
    fun findExactWithScroll(label: String, scrolls: Int = 4): AccessibilityNodeInfo? {
        fun lookup(): AccessibilityNodeInfo? {
            val r = root() ?: return null
            return findExact(r, label, includeDesc = false) ?: findExact(r, label, includeDesc = true)
        }
        lookup()?.let { return it }
        repeat(scrolls) {
            scrollForward()
            Thread.sleep(900)
            lookup()?.let { return it }
        }
        scrollToTop()
        repeat(scrolls) {
            lookup()?.let { return it }
            scrollForward()
            Thread.sleep(900)
        }
        return lookup()
    }

    /** Screen confirm rule (D47b): package com.android.settings + content-desc "Wireless debugging". */
    fun isWirelessDebuggingScreen(): Boolean {
        val root = root() ?: return false
        if (currentRootPackage(root) != pb.settingsPackage) return false
        if (!hasContentDesc(root, pb.screenContentDesc)) return false
        // The Developer options screen also has a switch with content-desc "Wireless debugging",
        // so also require a marker that exists only on the Wireless debugging screen.
        val texts = allTexts(root)
        return texts.contains(pb.label(Phrasebook.LABEL_USE_WIRELESS_DEBUGGING)) ||
            texts.contains(pb.label(Phrasebook.LABEL_PAIR_WITH_CODE)) ||
            texts.contains(pb.label(Phrasebook.LABEL_IP_ADDRESS_AND_PORT)) ||
            texts.contains(pb.switchLabel)
    }

    fun isDeveloperOptionsScreen(): Boolean {
        val root = root() ?: return false
        if (currentRootPackage(root) != pb.settingsPackage) return false
        if (hasContentDesc(root, pb.label(Phrasebook.LABEL_DEVELOPER_OPTIONS))) return true
        if (findExact(root, pb.label(Phrasebook.LABEL_USE_DEVELOPER_OPTIONS)) != null) return true
        return findExact(root, pb.label(Phrasebook.LABEL_WIRELESS_DEBUGGING)) != null &&
            findExact(root, pb.label(Phrasebook.LABEL_USB_DEBUGGING)) != null
    }

    /** Toggle state is on android:id/switch_widget. */
    fun isWirelessSwitchChecked(): Boolean {
        val root = root() ?: return false
        val sw = findById(root, pb.viewId(Phrasebook.ID_SWITCH_WIDGET))
        return sw != null && sw.isCheckable && sw.isChecked
    }

    /** Click target for the switch is com.android.settings:id/switch_bar. */
    fun clickSwitchBar(): Boolean {
        val root = root() ?: return false
        val bar = findById(root, pb.viewId(Phrasebook.ID_SWITCH_BAR))
        if (bar != null && bar.isClickable) return bar.performAction(AccessibilityNodeInfo.ACTION_CLICK) || gestureClick(bar)
        val text = findExact(root, pb.switchLabel)
        if (text != null) return click(text)
        val sw = findById(root, pb.viewId(Phrasebook.ID_SWITCH_WIDGET)) ?: return false
        return click(sw)
    }

    fun parseHostPort(value: String): HostPort? {
        val m = pb.regex(Phrasebook.REGEX_HOST_PORT).matchEntire(value.trim()) ?: return null
        val host = m.groupValues[1]
        val port = m.groupValues[2].toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return HostPort(host, port)
    }

    /**
     * Reads the "IP address & Port" summary row on the Wireless debugging screen.
     * Looks for a host:port value in the label row's subtree (label + siblings).
     */
    fun findHostPortOnWirelessScreen(): HostPort? {
        val root = root() ?: return null
        val label = findExact(root, pb.label(Phrasebook.LABEL_IP_ADDRESS_AND_PORT)) ?: return null
        val candidates = ArrayList<AccessibilityNodeInfo>()
        candidates.add(label)
        val parent = label.parent
        if (parent != null) collectSubtree(parent, candidates)
        for (n in candidates) {
            val text = norm(n.text)
            if (text.isEmpty() || text == pb.label(Phrasebook.LABEL_IP_ADDRESS_AND_PORT)) continue
            parseHostPort(text)?.let { return it }
        }
        return null
    }

    fun isPairingDialogOpen(): Boolean {
        val root = root() ?: return false
        if (findById(root, pb.viewId(Phrasebook.ID_PAIRING_CODE)) != null) return true
        if (findById(root, pb.viewId(Phrasebook.ID_IP_ADDR)) != null) return true
        val codeRe = pb.regex(Phrasebook.REGEX_PAIRING_CODE)
        return allTexts(root).any { codeRe.matches(it) }
    }

    /** Reads the code and address from the pairing dialog. Code by id, else exact 6-digit regex. */
    fun readPairingDialog(): PairingDialogValues? {
        val root = root() ?: return null
        val codeRe = pb.regex(Phrasebook.REGEX_PAIRING_CODE)
        val byId = norm(findById(root, pb.viewId(Phrasebook.ID_PAIRING_CODE))?.text)
        val code = if (codeRe.matches(byId)) byId else allTexts(root).firstOrNull { codeRe.matches(it) }
        ?: return null
        val addrText = norm(findById(root, pb.viewId(Phrasebook.ID_IP_ADDR))?.text)
        val hostPort = parseHostPort(addrText) ?: return null
        return PairingDialogValues(code = code, host = hostPort.host, pairingPort = hostPort.port)
    }

    fun waitFor(timeoutMs: Long, intervalMs: Long = 300, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(intervalMs)
        }
        return cond()
    }

    private companion object {
        val WS = Regex("\\s+")
    }
}
