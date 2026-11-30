package eg.mwri.imapbridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 36, 32, 24)
        }
        status = TextView(this).apply { textSize = 16f; text = statusText() }
        layout.addView(status)
        layout.addView(button("1) تفعيل خدمة الالتقاط") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        layout.addView(button("2) فتح تطبيق I-MAP") {
            val launch = packageManager.getLaunchIntentForPackage(ImapAccessibilityService.TARGET_PACKAGE)
            if (launch != null) startActivity(launch) else toast("تطبيق I-MAP غير مثبت")
        })
        layout.addView(button("تحديث حالة الالتقاط") { status.text = statusText() })
        layout.addView(button("تصدير البيانات الملتقطة TXT") {
            val data = readCapture()
            if (data.isBlank()) toast("لا توجد نصوص ملتقطة بعد. افتح تفاصيل الطبقة داخل I-MAP.")
            else createDocument("I_MAP_capture.txt", "text/plain", data, REQ_TXT)
        })
        layout.addView(button("تصدير KMZ من الإحداثيات الظاهرة") {
            val kml = buildKml(readCapture())
            if (kml == null) toast("لم أعثر على أزواج إحداثيات واضحة؛ لن أنشئ KMZ وهميًا.")
            else createDocument("I_MAP_visible_coordinates.kmz", "application/vnd.google-earth.kmz", kml, REQ_KMZ)
        })
        layout.addView(button("مسح الالتقاط المحلي") {
            File(filesDir, ImapAccessibilityService.DATA_FILE).delete()
            status.text = statusText()
            toast("تم مسح النسخة المحلية")
        })
        setContentView(layout)
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action() }
    }

    private fun statusText(): String {
        val f = File(filesDir, ImapAccessibilityService.DATA_FILE)
        val n = if (f.exists()) f.length() else 0L
        return "I-MAP Auto Bridge\n\nيلتقط النصوص التي يتيحها Android Accessibility من شاشة I-MAP.\nحجم البيانات الملتقطة: $n بايت\n\nملاحظة: الخريطة المرسومة كصورة/Canvas أو البيانات المخفية داخل قاعدة التطبيق قد لا تكون قابلة للقراءة بهذه الطريقة."
    }

    private fun readCapture(): String {
        val f = File(filesDir, ImapAccessibilityService.DATA_FILE)
        return if (f.exists()) f.readText() else ""
    }

    private fun createDocument(name: String, mime: String, content: String, request: Int) {
        pendingContent = content
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_TITLE, name)
        }
        startActivityForResult(intent, request)
    }

    @Deprecated("Deprecated by platform but retained for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK || data?.data == null) return
        try {
            contentResolver.openOutputStream(data.data!!)?.use { out ->
                if (requestCode == REQ_KMZ) {
                    ZipOutputStream(out).use { zip ->
                        zip.putNextEntry(ZipEntry("doc.kml"))
                        zip.write(pendingContent.toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                    }
                } else out.write(pendingContent.toByteArray(Charsets.UTF_8))
            }
            toast("تم حفظ الملف")
        } catch (e: Exception) { toast("فشل الحفظ: ${e.message}") }
    }

    private fun buildKml(text: String): String? {
        val regex = Regex("(?<![0-9.])(-?[0-9]{1,3}\\.[0-9]{4,})\\s*[,;]\\s*(-?[0-9]{1,2}\\.[0-9]{4,})(?![0-9.])")
        val points = regex.findAll(text).mapNotNull {
            val lon = it.groupValues[1].toDoubleOrNull() ?: return@mapNotNull null
            val lat = it.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
            if (lon !in -180.0..180.0 || lat !in -90.0..90.0) null else lon to lat
        }.distinct().toList()
        if (points.isEmpty()) return null
        val marks = points.mapIndexed { i, p ->
            "<Placemark><name>Point ${i + 1}</name><Point><coordinates>${p.first},${p.second},0</coordinates></Point></Placemark>"
        }.joinToString("")
        return "<?xml version=\\"1.0\\" encoding=\\"UTF-8\\"?><kml xmlns=\\"http://www.opengis.net/kml/2.2\\"><Document><name>I-MAP visible coordinates</name>$marks</Document></kml>"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    companion object {
        private const val REQ_TXT = 10
        private const val REQ_KMZ = 11
        private var pendingContent = ""
    }
}
