package eg.mwri.imapbridge

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Read-only ArcGIS REST catalog and feature downloader.
 * Uses only endpoints exposed by the server and an optional caller-supplied,
 * officially issued ArcGIS token. It does not inspect another app's private data.
 */
object ArcGISRestClient {
    const val DEFAULT_ROOT = "https://geoportal.mwri.gov.eg/server/rest/services"
    private const val PORTAL_ROOT = "https://geoportal.mwri.gov.eg/portal/sharing/rest"

    data class PortalItem(val id: String, val title: String, val type: String, val url: String)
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
    data class DownloadSummary(
        val outputDirectory: File,
        val report: String,
        val servicesFound: Int,
        val layersFound: Int,
        val layersDownloaded: Int,
        val featuresDownloaded: Long
    )
    private data class ServiceRef(val name: String, val type: String, val url: String)
    private data class LayerRef(val id: Int, val name: String, val url: String)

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
                messages += "$folder: متاح؛ مجلدات فرعية ${jsonStrings(json.optJSONArray("folders")).size}، خدمات ${jsonServices(json.optJSONArray("services")).size}."
            } catch (_: Exception) {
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
            tokenServiceUrl = info.optJSONObject("authInfo")?.optString("tokenServicesUrl")
                ?.takeIf { it.isNotBlank() }
                ?: info.optString("tokenServicesUrl").takeIf { it.isNotBlank() }
            messages += "بوابة ArcGIS Enterprise متاحة؛ الإصدار: ${portalVersion ?: "غير معلن"}."
            messages += "دعم OAuth معلن من البوابة: ${if (oauthSupported) "نعم" else "غير معلن"}."
            val groupId = "edf3803ecad4409a8ca747b2b43485f3"
            val query = enc("group:$groupId")
            val search = getJson("$PORTAL_ROOT/search?q=$query&num=100&start=1&f=pjson")
            val results = search.optJSONArray("results")
            publicItems = if (results == null) emptyList() else
                (0 until results.length()).mapNotNull { i ->
                    results.optJSONObject(i)?.let { item ->
                        val id = item.optString("id")
                        if (id.isBlank()) null else PortalItem(id, item.optString("title", "بدون عنوان"), item.optString("type", "غير محدد"), item.optString("url"))
                    }
                }
            messages += "عناصر مجموعة البيانات المفتوحة المعلنة: ${publicItems.size}."
        } catch (e: Exception) {
            messages += "تعذر قراءة فهرس Portal العام: ${e.message ?: "غير متاح"}."
        }
        return ProbeResult(rootJson.optString("currentVersion").takeIf { it.isNotBlank() }, folders, services, protected, portalVersion, oauthSupported, tokenServiceUrl, publicItems, messages)
    }

    /**
     * Requests a short-lived ArcGIS token from the Portal's advertised token service.
     * Credentials are passed only to that HTTPS endpoint and are never persisted.
     */
    fun generateToken(username: String, password: String): String {
        require(username.isNotBlank() && password.isNotBlank()) { "أدخل اسم المستخدم وكلمة المرور" }
        val endpoint = "$PORTAL_ROOT/generateToken"
        val params = listOf(
            "username" to username,
            "password" to password,
            "client" to "requestip",
            "expiration" to "60",
            "f" to "json"
        ).joinToString("&") { enc(it.first) + "=" + enc(it.second) }
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
        connection.outputStream.use { it.write(params.toByteArray(StandardCharsets.UTF_8)) }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP $code من خدمة تسجيل الدخول")
            val json = JSONObject(body)
            val token = json.optString("token")
            if (token.isBlank()) {
                val error = json.optJSONObject("error")
                val message = error?.optString("message") ?: "لم تصدر البوابة رمز دخول"
                throw IllegalStateException(message)
            }
            return token
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Enumerates every visible folder/service and downloads every queryable layer
     * using ArcGIS REST pagination. A token, if supplied, must be issued through
     * the organization's supported sign-in flow and remains in memory only.
     */
    fun downloadAll(
        outputDirectory: File,
        token: String? = null,
        progress: (String) -> Unit = {}
    ): DownloadSummary {
        require(outputDirectory.mkdirs() || outputDirectory.isDirectory) { "تعذر إنشاء مجلد النتائج" }
        val root = DEFAULT_ROOT
        val services = discoverServices(root, token, progress)
        val reportLines = mutableListOf<String>()
        reportLines += "ArcGIS REST bulk export"
        reportLines += "Root: $root"
        reportLines += "Services discovered: ${services.size}"
        val catalog = JSONArray()
        var layersFound = 0
        var layersDownloaded = 0
        var featureTotal = 0L

        services.forEachIndexed { serviceIndex, service ->
            progress("فحص الخدمة ${serviceIndex + 1}/${services.size}: ${service.name}")
            try {
                val metadata = getJson(withToken("${service.url}?f=pjson", token))
                val layers = metadata.optJSONArray("layers") ?: JSONArray()
                val tables = metadata.optJSONArray("tables") ?: JSONArray()
                val serviceEntry = JSONObject()
                    .put("name", service.name)
                    .put("type", service.type)
                    .put("url", service.url)
                    .put("metadata", metadata)
                catalog.put(serviceEntry)
                val allLayers = mutableListOf<LayerRef>()
                for (i in 0 until layers.length()) {
                    val item = layers.optJSONObject(i) ?: continue
                    val id = item.optInt("id", -1)
                    if (id >= 0) allLayers += LayerRef(id, item.optString("name", "Layer_$id"), "${service.url}/$id")
                }
                for (i in 0 until tables.length()) {
                    val item = tables.optJSONObject(i) ?: continue
                    val id = item.optInt("id", -1)
                    if (id >= 0) allLayers += LayerRef(id, item.optString("name", "Table_$id"), "${service.url}/$id")
                }
                layersFound += allLayers.size
                reportLines += "SERVICE ${service.name} [${service.type}] layers/tables=${allLayers.size}"
                allLayers.forEach { layer ->
                    progress("تنزيل ${layer.name} من ${service.name}")
                    try {
                        val layerMeta = getJson(withToken("${layer.url}?f=pjson", token))
                        val type = layerMeta.optString("type")
                        val capabilities = layerMeta.optString("capabilities")
                        if (type.contains("Group", true) || (!capabilities.contains("Query", true) && capabilities.isNotBlank())) {
                            reportLines += "SKIP ${service.name}/${layer.id}: غير قابل للاستعلام (type=$type, capabilities=$capabilities)"
                        } else {
                            val fileName = safeFileName("${service.name}_${layer.id}_${layer.name}") + ".geojson"
                            val target = File(outputDirectory, fileName)
                            val count = downloadLayer(layer, layerMeta, target, token, progress)
                            layersDownloaded++
                            featureTotal += count
                            reportLines += "OK ${service.name}/${layer.id} ${layer.name}: $count features -> ${target.name}"
                        }
                    } catch (e: Exception) {
                        reportLines += "ERROR ${service.name}/${layer.id} ${layer.name}: ${e.message}"
                    }
                }
            } catch (e: Exception) {
                reportLines += "SERVICE ERROR ${service.name}: ${e.message}"
            }
        }
        val report = (reportLines + listOf(
            "",
            "SUMMARY",
            "Services: ${services.size}",
            "Layers/tables discovered: $layersFound",
            "Layers downloaded: $layersDownloaded",
            "Features downloaded: $featureTotal",
            "Note: services/layers returning authorization or network errors are listed above; no access control was bypassed."
        )).joinToString("\n")
        File(outputDirectory, "export_report.txt").writeText(report, StandardCharsets.UTF_8)
        File(outputDirectory, "service_catalog.json").writeText(catalog.toString(2), StandardCharsets.UTF_8)
        return DownloadSummary(outputDirectory, report, services.size, layersFound, layersDownloaded, featureTotal)
    }

    private fun discoverServices(root: String, token: String?, progress: (String) -> Unit): List<ServiceRef> {
        val result = linkedMapOf<String, ServiceRef>()
        val visited = mutableSetOf<String>()
        fun scan(path: String) {
            if (!visited.add(path) || visited.size > 500) return
            val url = if (path.isBlank()) root else "$root/${path.split("/").joinToString("/") { pathSegment(it) }}"
            try {
                val json = getJson(withToken("$url?f=pjson", token))
                val folders = jsonStrings(json.optJSONArray("folders"))
                val services = json.optJSONArray("services") ?: JSONArray()
                for (i in 0 until services.length()) {
                    val item = services.optJSONObject(i) ?: continue
                    val name = item.optString("name")
                    val type = item.optString("type")
                    if (name.isBlank() || (type != "MapServer" && type != "FeatureServer")) continue
                    val fullName = if (name.contains("/")) name else listOf(path, name).filter { it.isNotBlank() }.joinToString("/")
                    val serviceUrl = "$root/${fullName.split("/").joinToString("/") { pathSegment(it) }}/$type"
                    result[serviceUrl] = ServiceRef(fullName, type, serviceUrl)
                }
                folders.forEach { folder ->
                    val child = listOf(path, folder).filter { it.isNotBlank() }.joinToString("/")
                    scan(child)
                }
            } catch (e: Exception) {
                progress("تعذر استكشاف ${if (path.isBlank()) "جذر الخدمات" else path}: ${e.message}")
            }
        }
        scan("")
        return result.values.toList()
    }

    private fun downloadLayer(layer: LayerRef, metadata: JSONObject, target: File, token: String?, progress: (String) -> Unit): Long {
        val objectIdField = metadata.optString("objectIdField", metadata.optString("objectIdFieldName", ""))
        val maxRecords = metadata.optInt("maxRecordCount", 1000).coerceIn(1, 5000)
        val featuresOut = BufferedWriter(OutputStreamWriter(target.outputStream(), StandardCharsets.UTF_8))
        var offset = 0
        var total = 0L
        var first = true
        val seenPageSignatures = mutableSetOf<String>()
        try {
            featuresOut.write("{\n")
            featuresOut.write("\"type\":\"FeatureCollection\",\n")
            featuresOut.write("\"name\":\"${jsonEscape(layer.name)}\",\n")
            featuresOut.write("\"features\":[\n")
            while (true) {
                val params = "where=1%3D1&outFields=*&returnGeometry=true&outSR=4326&f=geojson&resultOffset=$offset&resultRecordCount=$maxRecords"
                val url = withToken("${layer.url}/query?$params", token)
                val page = getJson(url)
                val features = page.optJSONArray("features") ?: JSONArray()
                val count = features.length()
                if (count == 0) break
                val signature = pageSignature(features, objectIdField)
                if (!seenPageSignatures.add(signature)) {
                    progress("توقف آمن: الخادم أعاد صفحة مكررة للطبقة ${layer.name}")
                    break
                }
                for (i in 0 until count) {
                    val feature = features.getJSONObject(i)
                    if (!first) featuresOut.write(",\n")
                    featuresOut.write(feature.toString())
                    first = false
                    total++
                }
                offset += count
                progress("${layer.name}: تم تنزيل $total معلم")
                val exceeded = page.optBoolean("exceededTransferLimit", false)
                if (!exceeded && count < maxRecords) break
                if (count < maxRecords && !exceeded) break
                if (offset > 10000000) throw IllegalStateException("تجاوزت الطبقة حد الأمان 10 ملايين معلم؛ يلزم تقسيمها حسب ObjectID.")
            }
            featuresOut.write("\n],\n")
            val spatialReference = metadata.optJSONObject("extent")?.optJSONObject("spatialReference")
                ?: metadata.optJSONObject("sourceSpatialReference")
            if (spatialReference != null) featuresOut.write("\"crs\":${spatialReference.toString()}\n")
            else featuresOut.write("\"crs\":null\n")
            featuresOut.write("}\n")
        } finally {
            featuresOut.close()
        }
        return total
    }

    private fun pageSignature(features: JSONArray, objectIdField: String): String {
        if (features.length() == 0) return "empty"
        val first = features.optJSONObject(0) ?: return "n=${features.length()}"
        val last = features.optJSONObject(features.length() - 1) ?: first
        val firstAttrs = first.optJSONObject("properties") ?: first.optJSONObject("attributes")
        val lastAttrs = last.optJSONObject("properties") ?: last.optJSONObject("attributes")
        val firstId = if (objectIdField.isNotBlank()) firstAttrs?.optString(objectIdField) else first.toString().hashCode().toString()
        val lastId = if (objectIdField.isNotBlank()) lastAttrs?.optString(objectIdField) else last.toString().hashCode().toString()
        return "$firstId|$lastId|${features.length()}"
    }

    private fun getJson(address: String): JSONObject {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 15000
        connection.readTimeout = 60000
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
                val message = error?.optString("message") ?: "ArcGIS access error"
                val details = error?.optJSONArray("details")?.let { arr -> (0 until arr.length()).joinToString("; ") { arr.optString(it) } }.orEmpty()
                throw IllegalStateException(if (details.isBlank()) message else "$message: $details")
            }
            return json
        } finally {
            connection.disconnect()
        }
    }

    private fun withToken(url: String, token: String?): String =
        if (token.isNullOrBlank()) url else url + (if (url.contains("?")) "&" else "?") + "token=" + enc(token)

    private fun pathSegment(value: String) = enc(value).replace("+", "%20")
    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun safeFileName(value: String) = value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(140)
    private fun jsonEscape(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")

    private fun jsonStrings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
    }
    private fun jsonServices(array: JSONArray?): List<String> {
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
