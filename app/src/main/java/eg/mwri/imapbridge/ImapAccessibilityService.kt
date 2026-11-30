package eg.mwri.imapbridge

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ImapAccessibilityService : AccessibilityService() {
    private var lastSnapshot = ""
    private var lastSavedAt = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() != TARGET_PACKAGE) return
        val now = System.currentTimeMillis()
        if (now - lastSavedAt < 900) return
        val lines = linkedSetOf<String>()
        try { rootInActiveWindow?.let { collect(it, lines, 0) } } catch (_: Exception) {}
        val body = lines.filter { it.isNotBlank() }.joinToString("\n")
        if (body.length < 3 || body == lastSnapshot) return
        lastSnapshot = body
        lastSavedAt = now
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))
        try {
            openFileOutput(DATA_FILE, MODE_APPEND).bufferedWriter().use {
                it.write("\n\n========== $stamp ==========\n$body\n")
            }
        } catch (_: Exception) {}
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableSet<String>, depth: Int) {
        if (depth > 35) return
        val t = node.text?.toString()?.trim().orEmpty()
        val d = node.contentDescription?.toString()?.trim().orEmpty()
        val id = node.viewIdResourceName?.trim().orEmpty()
        if (t.isNotEmpty()) out.add(t)
        if (d.isNotEmpty() && d != t) out.add(d)
        if (id.isNotEmpty() && (t.isNotEmpty() || d.isNotEmpty())) out.add("[$id]")
        for (i in 0 until node.childCount) {
            try { node.getChild(i)?.let { collect(it, out, depth + 1) } } catch (_: Exception) {}
        }
    }
    override fun onInterrupt() {}
    companion object {
        const val TARGET_PACKAGE = "com.mwri.map"
        const val DATA_FILE = "imap_capture.txt"
    }
}
