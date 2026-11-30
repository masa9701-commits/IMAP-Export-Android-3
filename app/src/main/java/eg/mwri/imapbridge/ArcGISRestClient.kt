package eg.mwri.imapbridge

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Read-only discovery of public ArcGIS Server and Portal catalog metadata.
 * This intentionally does not reuse another app's private session or bypass authentication.
 */
object ArcGISRestClient {
    const val DEFAULT_ROOT = "https://geoportal.mwri.gov.eg/server/rest/services"
    private const val PORTAL_ROOT = "https://geoportal.mwri.gov.eg/portal/sharing/rest"

    data class PortalItem(
        val id: String,
        val title: String,
        val type: String,
        val url: String
    )

    data class ProbeResult(
        val rootVersion: String?,
        val folders: List<String>,
        val services: List<String>,
        val protectedFolders: List<String>,
        val portalVersion: String?,
        val oauthSupported: Boolean,
        val tokenServiceUrl: String?,
        val publicItems: List<PortalItem>,
        val messages: List<String>
    )

    fun discover(rootInput: String = DEFAULT_ROOT): ProbeResult {
        val root = rootInput.trim().trimEnd('/')
        require(root.startsWith("https://")) { "يجب استخدام عنوان HTTPS آمن." }
        val messages = mutableListOf<String>()

        val rootJson = getJson("$root?f=pjson")
        val folders = jsonStrings(rootJson.optJSONArray("folders"))
        val services = jsonServices(rootJson.optJSONArray("services"))
        messages += "تم الوصول إلى دليل خدمات ArcGIS Server."
        messages += "إصدار ArcGIS Server: ${rootJson.optString("currentVersion", "غير معلن")}"
        messages += "المجلدات الظاهرة: ${folders.size} | الخدمات المباشرة: ${services.size}"

        val protected = mutableListOf<String>()
        folders.forEach { folder ->
            try {
                val json = getJson("$root/${pathSegment(folder)}?f=pjson")
                val childFolders = jsonStrings(json.optJSONArray("folders"))
                val childServices = jsonServices(json.optJSONArray("services"))
                messages += "$folder: متاح؛ مجلدات فرعية ${childFolders.size}، خدمات ${childServices.size}."
            } catch (e: Exception) {
                protected += folder
                messages += "$folder: غير متاح للقراءة العامة؛ قد يتطلب تسجيل دخول أو صلاحية."
            }
        }

        var portalVersion: String? = null
        var oauthSupported = false
        var tokenServiceUrl: String? = null
        var publicItems = emptyList<PortalItem>()
        try {
            val info = getJson("$PORTAL_ROOT/portals/info?f=pjson")
            portalVersion = info.optString("currentVersion").takeIf { it.isNotBlank() }
            oauthSupported = info.optBoolean("supportsOAuth", false)
            tokenServiceUrl = info.optString("tokenServicesUrl")
                .takeIf { it.isNotBlank() }
                ?: "https://geoportal.mwri.gov.eg/portal/sharing/rest/generateToken"
            messages += "بوابة ArcGIS Enterprise متاحة؛ الإصدار: ${portalVersion ?: "غير معلن"}."
            messages += "دعم OAuth معلن من البوابة: ${if (oauthSupported) "نعم" else "غير معلن"}."
            // Search only the portal's publicly advertised Open Data group.
            val groupId = "edf3803ecad4409a8ca747b2b43485f3"
            val query = URLEncoder.encode("group:$groupId", "UTF-8")
            val search = getJson("$PORTAL_ROOT/search?q=$query&num=100&start=1&f=pjson")
            val results = search.optJSONArray("results")
            publicItems = if (results == null) emptyList() else
                (0 until results.length()).mapNotNull { i ->
                    results.optJSONObject(i)?.let { item ->
                        val id = item.optString("id")
                        if (id.isBlank()) null else PortalItem(
                            id,
                            item.optString("title", "بدون عنوان"),
                            item.optString("type", "غير محدد"),
                            item.optString("url")
                        )
                    }
                }
            messages += "عناصر مجموعة البيانات المفتوحة المعلنة: ${publicItems.size}."
        } catch (e: Exception) {
            messages += "تعذر قراءة فهرس Portal العام: ${e.message ?: "غير متاح"}."
        }

        return ProbeResult(
            rootJson.optString("currentVersion").takeIf { it.isNotBlank() },
            folders, services, protected, portalVersion, oauthSupported,
            tokenServiceUrl, publicItems, messages
        )
    }

    private fun pathSegment(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun getJson(address: String): JSONObject {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 12000
        connection.readTimeout = 25000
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
