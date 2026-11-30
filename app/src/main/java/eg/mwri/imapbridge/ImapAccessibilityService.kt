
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

    override fun onServiceConnected() {
        super.onServiceConnected()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null) return

            val packageName = event.packageName?.toString() ?: return

            if (packageName != TARGET_PACKAGE) return

            val now = System.currentTimeMillis()

            if (now - lastSavedAt < 1000) return

            val lines = linkedSetOf<String>()

            val root = rootInActiveWindow ?: return

            try {
                collect(root, lines, 0)
            } finally {
                root.recycle()
            }

            val body = lines
                .filter { it.isNotBlank() }
                .joinToString("\n")

            if (body.length < 3 || body == lastSnapshot) return

            lastSnapshot = body
            lastSavedAt = now

            val stamp = SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss",
                Locale.US
            ).format(Date(now))

            openFileOutput(DATA_FILE, MODE_APPEND).bufferedWriter().use {
                it.write("\n\n========== $stamp ==========\n")
                it.write(body)
                it.write("\n")
            }

        } catch (_: Exception) {
            // تجاهل أخطاء القراءة المؤقتة حتى لا تتوقف الخدمة
        }
    }

    private fun collect(
        node: AccessibilityNodeInfo,
        out: MutableSet<String>,
        depth: Int
    ) {
        if (depth > 30 || out.size > 2000) return

        try {
            val text = node.text?.toString()?.trim().orEmpty()
            val description =
                node.contentDescription?.toString()?.trim().orEmpty()

            val viewId = try {
                node.viewIdResourceName?.trim().orEmpty()
            } catch (_: Exception) {
                ""
            }

            if (text.isNotEmpty()) out.add(text)

            if (description.isNotEmpty() && description != text) {
                out.add(description)
            }

            if (viewId.isNotEmpty() &&
                (text.isNotEmpty() || description.isNotEmpty())
            ) {
                out.add("[$viewId]")
            }

            val count = node.childCount

            for (i in 0 until count) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                }

                if (child != null) {
                    try {
                        collect(child, out, depth + 1)
                    } finally {
                        child.recycle()
                    }
                }
            }

        } catch (_: Exception) {
            // قد تتغير عناصر الشاشة أثناء القراءة
        }
    }

    override fun onInterrupt() {
    }

    companion object {
        const val TARGET_PACKAGE = "com.mwri.map"
        const val DATA_FILE = "imap_capture.txt"
    }
}
