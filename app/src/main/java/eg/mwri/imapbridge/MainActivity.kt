package eg.mwri.imapbridge

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private val batchesDir by lazy { File(filesDir, "kml_batches").apply { mkdirs() } }
    private val incomingDir by lazy { File(filesDir, "incoming").apply { mkdirs() } }
    private var exportBytes: ByteArray = byteArrayOf()
    private var kmzBytes: ByteArray = byteArrayOf()
    private var arcGisZipFile: File? = null
    private var arcGisToken: String? = null
    private val prefs by lazy { getSharedPreferences("review", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(24,24,24,24) }
        layout.addView(TextView(this).apply { text="I-MAP GIS | مراجعة الاكتمال"; textSize=23f })
        summary = TextView(this).apply { textSize=17f; setPadding(0,14,0,10) }; layout.addView(summary)
        status = TextView(this).apply { textSize=14f; setPadding(0,8,0,12) }; layout.addView(status)
        layout.addView(button("إضافة ملفات KML / KMZ (دفعات)") { chooseFiles() })
        layout.addView(button("فتح I-MAP وبدء جلسة الالتقاط") { openImap() })
        layout.addView(button("فحص الاتصال بخدمات GIS التابعة للوزارة") { probeArcGIS() })
        layout.addView(button("تسجيل الدخول لخدمات GIS بحسابك (اختياري)") { promptArcGisLogin() })
        layout.addView(button("تنزيل جميع طبقات GIS المتاحة من الخادم") { downloadArcGisLayers() })
        layout.addView(button("استيراد سجل الالتقاط من I-MAP") { importCaptureLog() })
        layout.addView(button("إجراء مراجعة وتحليل شامل") { analyzeAll() })
        layout.addView(button("تصدير KMZ مباشرة") { if(kmzBytes.isNotEmpty()) saveKmzOutput() else toast("اعمل تحليل أولاً") })
        layout.addView(button("حفظ حزمة النتائج ZIP (اختياري)") { if(exportBytes.isNotEmpty()) saveZipOutput() else toast("اعمل تحليل أولاً") })
        layout.addView(button("تحديث حالة المراجعة") { refreshStatus() })
        layout.addView(button("فتح إعدادات التقاط الشاشة") { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) })

        layout.addView(button("فتح مجلد الوارد ومراجعة الملفات") { showIncomingSummary() })
        setContentView(ScrollView(this).apply { addView(layout) })
        handleIncomingIntent(intent)
        refreshStatus()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIncomingIntent(intent)
        }
    }

    private fun handleIncomingIntent(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = linkedSetOf<Uri>()
        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        }
        var accepted = 0
        var rejected = 0
        uris.forEach { uri ->
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException("تعذر فتح الملف")
                val guessed = queryDisplayName(uri) ?: "shared_${System.currentTimeMillis()}"
                val safe = guessed.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
                val ext = safe.substringAfterLast('.', "").lowercase(Locale.US)
                val name = if (safe.contains('.')) safe else "$safe.${extensionFor(intent.type)}"
                File(incomingDir, "${System.currentTimeMillis()}_$name").writeBytes(bytes)
                when {
                    ext == "kml" || looksLikeKml(bytes) -> {
                        saveBatch(bytes, name)
                        accepted++
                    }
                    ext == "kmz" || intent.type?.contains("kmz", true) == true -> {
                        accepted += importKmzBytes(bytes, name)
                    }
                    ext == "json" || ext == "geojson" || intent.type?.contains("geo+json", true) == true -> accepted++
                    ext == "csv" || intent.type == "text/csv" -> accepted++
                    else -> rejected++
                }
            } catch (e: Exception) {
                rejected++
                status.text = "تعذر استيراد عنصر مشاركة: ${e.message}"
            }
        }
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (sharedText.isNotBlank()) {
            File(incomingDir, "shared_text_${System.currentTimeMillis()}.txt").writeText(sharedText)
            accepted++
        }
        toast("استقبل التطبيق $accepted عنصرًا، تعذر تصنيف $rejected. الملفات الأصلية محفوظة في الوارد.")
        refreshStatus()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    private fun extensionFor(mime: String?): String = when {
        mime?.contains("kmz", true) == true -> "kmz"
        mime?.contains("kml", true) == true || mime?.contains("xml", true) == true -> "kml"
        mime?.contains("geo+json", true) == true || mime?.contains("json", true) == true -> "geojson"
        mime == "text/csv" -> "csv"
        else -> "bin"
    }

    private fun looksLikeKml(bytes: ByteArray): Boolean {
        val head = bytes.take(4096).toByteArray().toString(Charsets.UTF_8)
        return head.contains("<kml", true) && head.contains("http://www.opengis.net/kml", true)
    }

    private fun importKmzBytes(bytes: ByteArray, sourceName: String): Int {
        var count = 0
        java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".kml", true)) {
                    val data = zip.readBytes()
                    if (looksLikeKml(data)) {
                        saveBatch(data, sourceName.substringBeforeLast('.') + "_" + entry.name.substringAfterLast('/'))
                        count++
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return count
    }

    private fun showIncomingSummary() {
        val files = incomingDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()
        val details = files.take(30).joinToString("\n") { "${it.name} — ${it.length()} بايت" }
        android.app.AlertDialog.Builder(this)
            .setTitle("الملفات المستلمة (${files.size})")
            .setMessage(if (details.isBlank()) "لا توجد ملفات واردة." else details)
            .setPositiveButton("موافق", null)
            .show()
    }
    private fun button(label:String, action:()->Unit)=Button(this).apply { text=label; setOnClickListener{action()} }
    private fun probeArcGIS() {
        status.text = "جارٍ فحص دليل خدمات GIS الرسمي... يرجى الانتظار."
        Thread {
            try {
                val result = ArcGISRestClient.discover()
                val report = buildString {
                    appendLine("نتيجة فحص ArcGIS REST")
                    appendLine("إصدار الخادم: ${result.rootVersion ?: "غير معروف"}")
                    appendLine("المجلدات الظاهرة: ${result.folders.joinToString()}")
                    appendLine("الخدمات المباشرة: ${result.services.joinToString().ifBlank { "لا توجد" }}")
                    appendLine("إصدار Portal: ${result.portalVersion ?: "غير معروف"}")
                    appendLine("دعم OAuth: ${if (result.oauthSupported) "متاح حسب تعريف البوابة" else "غير معلن"}")
                    appendLine("عنوان خدمة المصادقة المعلنة: ${result.tokenServiceUrl ?: "غير محدد"}")
                    appendLine("عناصر مجموعة البيانات المفتوحة: ${result.publicItems.size}")
                    result.publicItems.forEach { item ->
                        appendLine("- ${item.title} | ${item.type} | ${item.url.ifBlank { "لا يوجد رابط خدمة مباشر" }} | ID: ${item.id}")
                    }
                    appendLine()
                    result.messages.forEach { appendLine(it) }
                    appendLine()
                    if (result.protectedFolders.isNotEmpty()) {
                        appendLine("النتيجة: المجلدات المهمة محمية وتتطلب جلسة دخول مصرح بها.")
                        appendLine("لم يتم تجاوز تسجيل الدخول أو تخزين أي بيانات اعتماد.")
                    } else {
                        appendLine("النتيجة: تم فحص المجلدات المتاحة دون مصادقة إضافية.")
                    }
                }
                runOnUiThread {
                    status.text = report
                    prefs.edit().putString("arcgis_probe", report).apply()
                    toast("انتهى فحص خدمات GIS. راجع نتيجة الفحص.")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "تعذر فحص خدمات GIS: ${e.message ?: "خطأ اتصال"}"
                    toast("فشل الاتصال بخدمات GIS")
                }
            }
        }.start()
    }

    private fun promptArcGisLogin() {
        val user = EditText(this).apply {
            hint = "اسم مستخدم بوابة GIS"
            setSingleLine(true)
        }
        val pass = EditText(this).apply {
            hint = "كلمة المرور"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 12, 32, 0)
            addView(user)
            addView(pass)
            addView(TextView(this@MainActivity).apply {
                text = "سيتم إرسال البيانات إلى خدمة تسجيل الدخول الرسمية عبر HTTPS فقط. لن تُحفظ كلمة المرور؛ رمز الدخول المؤقت يبقى في ذاكرة التطبيق حتى إغلاقه."
                textSize = 12f
                setPadding(0, 12, 0, 0)
            })
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("تسجيل دخول ArcGIS")
            .setView(form)
            .setPositiveButton("تسجيل الدخول") { _, _ ->
                val username = user.text.toString()
                val password = pass.text.toString()
                pass.setText("")
                status.text = "جارٍ التحقق من الحساب لدى بوابة GIS الرسمية..."
                Thread {
                    try {
                        val token = ArcGISRestClient.generateToken(username, password)
                        arcGisToken = token
                        runOnUiThread {
                            status.text = "تم الحصول على رمز دخول مؤقت. يمكنك الآن بدء تنزيل الطبقات المسموح بها."
                            toast("تم تسجيل الدخول بنجاح؛ لم يتم حفظ كلمة المرور.")
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            status.text = "تعذر تسجيل الدخول إلى بوابة GIS: ${e.message}"
                            toast("فشل تسجيل الدخول؛ تحقق من نوع الحساب أو بياناته.")
                        }
                    }
                }.start()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun downloadArcGisLayers() {
        status.text = "جارٍ استكشاف خدمات ArcGIS وتنزيل الطبقات القابلة للاستعلام..."
        Thread {
            try {
                val outDir = File(filesDir, "arcgis_export_${System.currentTimeMillis()}").apply { mkdirs() }
                val result = ArcGISRestClient.downloadAll(outDir, arcGisToken) { message ->
                    runOnUiThread { status.text = message }
                }
                val zipFile = File(cacheDir, "I_MAP_ArcGIS_Export_${System.currentTimeMillis()}.zip")
                java.util.zip.ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                    outDir.walkTopDown().filter { it.isFile }.forEach { file ->
                        val relative = file.relativeTo(outDir).invariantSeparatorsPath
                        zip.putNextEntry(java.util.zip.ZipEntry(relative))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                arcGisZipFile = zipFile
                runOnUiThread {
                    status.text = result.report
                    android.app.AlertDialog.Builder(this)
                        .setTitle("اكتمل فحص وتنزيل ArcGIS")
                        .setMessage("الخدمات المكتشفة: ${result.servicesFound}\nالطبقات والجداول: ${result.layersFound}\nالطبقات المنزلة: ${result.layersDownloaded}\nالمعالم المنزلة: ${result.featuresDownloaded}\n\nيمكن حفظ التقرير والبيانات في ملف ZIP.")
                        .setPositiveButton("حفظ ZIP") { _, _ ->
                            val save = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/zip"
                                putExtra(Intent.EXTRA_TITLE, "I_MAP_ArcGIS_Export.zip")
                            }
                            startActivityForResult(save, 22)
                        }
                        .setNegativeButton("إغلاق", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "تعذر تنزيل خدمات GIS: ${e.message}"
                    toast("فشل تنزيل طبقات GIS")
                }
            }
        }.start()
    }

    private fun openImap() {
        val launch = packageManager.getLaunchIntentForPackage(ImapAccessibilityService.TARGET_PACKAGE)
        if (launch == null) {
            toast("تطبيق I-MAP غير مثبت أو غير متاح لهذا المستخدم.")
            return
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        toast("تم فتح I-MAP. تنقّل إلى طبقات أبشواي؛ خدمة الالتقاط ستسجل عناصر الواجهة المتاحة.")
    }

    private fun chooseFiles() {
        val intent=Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="*/*"; putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("application/vnd.google-earth.kml+xml","application/vnd.google-earth.kmz","application/xml","text/xml","application/zip")); putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true) }
        startActivityForResult(intent,10)
    }
    @Deprecated("legacy picker callback")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(resultCode!=RESULT_OK||data==null)return
        if(requestCode==10) {
            val uris=mutableListOf<Uri>()
            data.clipData?.let { for(i in 0 until it.itemCount) uris.add(it.getItemAt(i).uri) } ?: data.data?.let{uris.add(it)}
            var saved=0; var skipped=0
            uris.forEach { uri ->
                try {
                    val raw=contentResolver.openInputStream(uri)?.use{it.readBytes()} ?: return@forEach
                    val fileName=uri.lastPathSegment?.substringAfterLast('/') ?: "batch_${System.currentTimeMillis()}"
                    if(fileName.endsWith(".kmz",true)) {
                        val zip=java.util.zip.ZipInputStream(raw.inputStream()); var entry=zip.nextEntry
                        while(entry!=null) { if(entry.name.endsWith(".kml",true)) { val bytes=zip.readBytes(); if(bytes.toString(Charsets.UTF_8).contains("<kml",true)){saveBatch(bytes,entry.name);saved++} }; entry=zip.nextEntry }; zip.close()
                    } else if(raw.toString(Charsets.UTF_8).contains("<kml",true)) { saveBatch(raw,fileName); saved++ } else skipped++
                } catch(e:Exception) { skipped++; toast("تعذر قراءة الملف: ${e.message}") }
            }
            toast("أضيف $saved ملف/دفعة، تجاهل $skipped"); refreshStatus()
        } else if((requestCode==20||requestCode==21)&&data.data!=null) {
            try {
                val bytes=if(requestCode==21)kmzBytes else exportBytes
                contentResolver.openOutputStream(data.data!!)?.use{it.write(bytes)}
                toast(if(requestCode==21)"تم حفظ KMZ مباشرة" else "تم حفظ حزمة ZIP")
            } catch(e:Exception){toast("فشل الحفظ: ${e.message}")}
        } else if(requestCode==22 && data.data!=null) {
            try {
                val source=arcGisZipFile ?: throw IllegalStateException("ملف التصدير غير موجود")
                contentResolver.openOutputStream(data.data!!)?.use { output -> source.inputStream().use { input -> input.copyTo(output) } }
                toast("تم حفظ حزمة تنزيل طبقات GIS")
            } catch(e:Exception) { toast("فشل حفظ حزمة GIS: ${e.message}") }
        }
    }
    private fun saveBatch(bytes:ByteArray,name:String) {
        val safe=name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"),"_").let{if(it.endsWith(".kml",true))it else "batch_${System.currentTimeMillis()}.kml"}
        var dest=File(batchesDir,safe); if(dest.exists())dest=File(batchesDir,"${System.currentTimeMillis()}_$safe"); dest.writeBytes(bytes)
    }
    private fun importCaptureLog() {
        val log=File(filesDir,ImapAccessibilityService.DATA_FILE)
        if(!log.exists()||log.length()==0L){toast("لا يوجد سجل ملتقط بعد. فعّل خدمة إمكانية الوصول ثم استخدم I-MAP.");return}
        log.copyTo(File(batchesDir,"capture_log_${System.currentTimeMillis()}.txt"),true)
        toast("حفظ نسخة من سجل الالتقاط. السجل نصي وليس GIS."); refreshStatus()
    }
    private fun allBatchFiles():List<Pair<String,ByteArray>> {
        val list=mutableListOf<Pair<String,ByteArray>>(); assets.open("doc.kml").use{list.add("doc.kml" to it.readBytes())}
        batchesDir.listFiles()?.filter{it.isFile&&it.extension.equals("kml",true)}?.sortedBy{it.name}?.forEach{list.add(it.name to it.readBytes())}; return list
    }
    private fun analyzeAll() {
        try {
            val batches=allBatchFiles(); val results=batches.map{(name,bytes)->name to GISProcessor.process(bytes)}
            val totalLines=results.sumOf{it.second.csv.lineSequence().drop(1).count{line->line.isNotBlank()}}
            val vertices=results.sumOf{it.second.summary.substringAfter("نقاط هندسية: ").toIntOrNull()?:0}
            val report=buildString {
                appendLine("I-MAP GIS - تقرير مراجعة الاكتمال")
                appendLine("وقت المراجعة: "+SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.US).format(Date()))
                appendLine("ملاحظة: المراجعة للملفات المتاحة فقط، ولا تثبت اكتمال قاعدة I-MAP أو البيانات غير المحملة.")
                appendLine("ملفات KML: ${results.size} | الخطوط الصالحة: $totalLines | نقاط الخطوط: $vertices")
                results.forEach{appendLine("\n[${it.first}]");appendLine(it.second.summary)}
            }
            val merged=buildCombinedKml(results); val csv=buildInventory(results)
            val capture=File(filesDir,ImapAccessibilityService.DATA_FILE).takeIf{it.exists()}?.readText().orEmpty()
            kmzBytes=zipKml(merged); exportBytes=zipOutput(merged,csv,report,batches,capture)
            prefs.edit().putString("report",report).putString("stats","ملفات: ${results.size} | خطوط: $totalLines | نقاط: $vertices").putLong("review_time",System.currentTimeMillis()).apply()
            refreshStatus(); toast("انتهى التحليل. راجع التقرير ثم احفظ الحزمة.")
        }catch(e:Exception){status.text="فشل التحليل: ${e.message}";toast("خطأ التحليل: ${e.message}")}
    }
    private fun buildInventory(items:List<Pair<String,GISProcessor.Result>>):String {
        val header="source,index,name,class,vertices,start_lon,start_lat,end_lon,end_lat,component"
        val rows=items.joinToString("\n"){(batch,r)->r.csv.lineSequence().drop(1).filter{it.isNotBlank()}.joinToString("\n"){ "$batch,$it" }}
        return "$header\n$rows"
    }
    private fun buildCombinedKml(items:List<Pair<String,GISProcessor.Result>>):String {
        val folders=items.joinToString("\n"){(batch,result)->
            val doc=DocumentBuilderFactory.newInstance().apply{isNamespaceAware=true}.newDocumentBuilder().parse(result.kml.byteInputStream())
            val pms=doc.getElementsByTagNameNS("*","Placemark"); val content=buildString{for(i in 0 until pms.length)append(nodeXml(pms.item(i)))}
            "<Folder><name>${escape(batch)}</name>$content</Folder>"
        }
        return """<?xml version="1.0" encoding="UTF-8"?><kml xmlns="http://www.opengis.net/kml/2.2"><Document><name>I-MAP GIS - Batch Merge</name><Style id="canal"><LineStyle><color>ffc07000</color><width>3</width></LineStyle></Style><Style id="drain"><LineStyle><color>ff008cff</color><width>3</width></LineStyle></Style>$folders</Document></kml>"""
    }
    private fun nodeXml(node:org.w3c.dom.Node):String { val t=javax.xml.transform.TransformerFactory.newInstance().newTransformer(); t.setOutputProperty(javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION,"yes"); val w=java.io.StringWriter();t.transform(javax.xml.transform.dom.DOMSource(node),javax.xml.transform.stream.StreamResult(w));return w.toString() }
    private fun zipOutput(kml:String,csv:String,report:String,raw:List<Pair<String,ByteArray>>,capture:String):ByteArray {
        val out=java.io.ByteArrayOutputStream();ZipOutputStream(out).use{z->
            fun put(n:String,b:ByteArray){z.putNextEntry(ZipEntry(n));z.write(b);z.closeEntry()}
            fun put(n:String,s:String)=put(n,s.toByteArray(Charsets.UTF_8))
            put("merged_network.kml",kml);put("inventory.csv",csv);put("review_report.txt",report);put("merged_network.kmz",zipKml(kml))
            if(capture.isNotBlank())put("imap_accessibility_capture.txt",capture)
            raw.forEachIndexed{i,p->put("raw_batches/${i+1}_${p.first.replace(Regex("[^A-Za-z0-9._-]"),"_")}",p.second)}
        };return out.toByteArray()
    }
    private fun zipKml(kml:String):ByteArray { val o=java.io.ByteArrayOutputStream();ZipOutputStream(o).use{z->z.putNextEntry(ZipEntry("doc.kml"));z.write(kml.toByteArray());z.closeEntry()};return o.toByteArray() }
    private fun saveKmzOutput(){val i=Intent(Intent.ACTION_CREATE_DOCUMENT).apply{addCategory(Intent.CATEGORY_OPENABLE);type="application/vnd.google-earth.kmz";putExtra(Intent.EXTRA_TITLE,"I_MAP_Export_${System.currentTimeMillis()}.kmz")};startActivityForResult(i,21)}
    private fun saveZipOutput(){val i=Intent(Intent.ACTION_CREATE_DOCUMENT).apply{addCategory(Intent.CATEGORY_OPENABLE);type="application/zip";putExtra(Intent.EXTRA_TITLE,"I_MAP_GIS_Review_${System.currentTimeMillis()}.zip")};startActivityForResult(i,20)}
    private fun refreshStatus(){
        val count=batchesDir.listFiles()?.count{it.isFile&&it.extension.equals("kml",true)}?:0;val review=prefs.getLong("review_time",0L);val log=File(filesDir,ImapAccessibilityService.DATA_FILE)
        summary.text="آخر نتيجة: ${prefs.getString("stats","لم يتم التحليل بعد")}\nدفعات KML الإضافية: $count\nسجل الالتقاط: ${if(log.exists())"${log.length()} بايت" else "لا يوجد"}\nآخر مراجعة: ${if(review>0)SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.US).format(Date(review)) else "لم تتم"}"
        status.text=prefs.getString("report","أضف الدفعات ثم اضغط مراجعة وتحليل.")
    }
    private fun escape(s:String)=s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
    private fun toast(s:String)=Toast.makeText(this,s,Toast.LENGTH_LONG).show()
}
