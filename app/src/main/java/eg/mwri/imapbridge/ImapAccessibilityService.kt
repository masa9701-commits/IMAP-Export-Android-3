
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
            lines.add("EVENT type=" + event.eventType + " package=" + packageName + " class=" + (event.className?.toString() ?: "") + " window=" + event.windowId)
            event.text?.map { it.toString().trim() }?.filter { it.isNotEmpty() }?.forEach { lines.add("EVENT_TEXT: " + it) }
            event.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { lines.add("EVENT_DESC: " + it) }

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

            val className = node.className?.toString().orEmpty()
            val info = buildString {
                append("NODE depth=").append(depth)
                if (className.isNotBlank()) append(" class=").append(className)
                if (viewId.isNotBlank()) append(" id=").append(viewId)
                if (node.isClickable) append(" clickable=true")
                if (node.isScrollable) append(" scrollable=true")
                if (node.isSelected) append(" selected=true")
                if (node.isChecked) append(" checked=true")
                if (text.isNotBlank()) append(" text=").append(text)
                if (description.isNotBlank() && description != text) append(" desc=").append(description)
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                append(" bounds=").append(rect.left).append(",").append(rect.top).append(",").append(rect.right).append(",").append(rect.bottom)
            }
            if (info.length > ("NODE depth=" + depth).length) out.add(info)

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
