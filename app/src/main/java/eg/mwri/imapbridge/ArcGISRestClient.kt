package eg.mwri.imapbridge

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Read-only ArcGIS REST discovery client.
 * Does not bypass authentication or persist credentials/tokens.
 */
object ArcGISRestClient {
    const val DEFAULT_ROOT = "https://geoportal.mwri.gov.eg/server/rest/services"

    data class ProbeResult(
        val rootVersion: String?,
        val folders: List<String>,
        val services: List<String>,
        val protectedFolders: List<String>,
        val messages: List<String>
    )

    fun discover(rootInput: String = DEFAULT_ROOT): ProbeResult {
        val root = rootInput.trim().trimEnd('/')
        require(root.startsWith("https://")) { "يجب استخدام عنوان HTTPS آمن." }
        val messages = mutableListOf<String>()
        val rootJson = getJson("$root?f=pjson")
        val folders = jsonStrings(rootJson.optJSONArray("folders"))
        val services = jsonServices(rootJson.optJSONArray("services"))
        messages += "تم الوصول إلى دليل خدمات ArcGIS."
        messages += "إصدار ArcGIS: ${rootJson.optString("currentVersion", "غير معلن")}"
        messages += "المجلدات الظاهرة: ${folders.size} | الخدمات المباشرة: ${services.size}"

        val protected = mutableListOf<String>()
        // Probe only relevant published folders; no credentials or bypass attempts.
        listOf("Masaqi", "Mobile_apps", "All_Layers").forEach { folder ->
            if (folders.any { it.equals(folder, ignoreCase = true) }) {
                try {
                    val json = getJson("$root/$folder?f=pjson")
                    val childFolders = jsonStrings(json.optJSONArray("folders"))
                    val childServices = jsonServices(json.optJSONArray("services"))
                    messages += "$folder: متاح؛ مجلدات فرعية ${childFolders.size}، خدمات ${childServices.size}."
                } catch (e: Exception) {
                    protected += folder
                    messages += "$folder: يتطلب تسجيل دخول أو صلاحية قراءة ( ${e.message ?: "غير متاح"} )."
                }
            }
        }
        return ProbeResult(
            rootJson.optString("currentVersion").takeIf { it.isNotBlank() },
            folders, services, protected, messages
        )
    }

    private fun getJson(address: String): JSONObject {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 12000
        connection.readTimeout = 20000
        connection.setRequestProperty("Accept", "application/json")
        connection.instanceFollowRedirects = true
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val json = try { JSONObject(body) } catch (_: Exception) {
                throw IllegalStateException("الخادم أعاد صفحة دخول/HTML بدل JSON")
            }
            if (json.has("error")) {
                val error = json.optJSONObject("error")
                throw IllegalStateException(error?.optString("message") ?: "ArcGIS access error")
            }
            return json
        } finally {
            connection.disconnect()
        }
    }

    private fun jsonStrings(array: org.json.JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
    }

    private fun jsonServices(array: org.json.JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { item ->
                val name = item.optString("name")
                val type = item.optString("type")
                if (name.isNotBlank()) "$name ($type)" else null
            }
        }
    }
}
