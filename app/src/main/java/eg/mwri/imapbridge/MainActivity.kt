package eg.mwri.imapbridge

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.*
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val batchesDir by lazy { File(filesDir,"kml_batches").apply { mkdirs() } }
    private var exportBytes: ByteArray = byteArrayOf()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(28,28,28,28) }
        layout.addView(TextView(this).apply { text="I-MAP GIS Processor"; textSize=24f })
        status=TextView(this).apply { textSize=16f; setPadding(0,16,0,16) }
        layout.addView(status)
        layout.addView(button("إضافة دفعة KML جديدة") { chooseKml() })
        layout.addView(button("تحليل الداتا وتجهيز المخرجات") { analyzeAll() })
        layout.addView(button("حفظ KMZ + CSV + التقرير (ZIP)") { if(exportBytes.isNotEmpty()) saveOutput() else toast("حلّل الداتا أولًا") })
        layout.addView(button("عرض الدفعات الموجودة") { refreshStatus() })
        setContentView(ScrollView(this).apply { addView(layout) })
        refreshStatus()
    }
    private fun button(text:String, action:()->Unit)=Button(this).apply { this.text=text; setOnClickListener{action()} }
    private fun chooseKml() {
        val intent=Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="*/*"; putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("application/vnd.google-earth.kml+xml","application/xml","text/xml")); putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true) }
        startActivityForResult(intent,10)
    }
    @Deprecated("legacy picker callback")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==10&&resultCode==RESULT_OK&&data!=null){
            val uris= mutableListOf<Uri>()
            data.clipData?.let { for(i in 0 until it.itemCount) uris.add(it.getItemAt(i).uri) } ?: data.data?.let{uris.add(it)}
            var saved=0
            uris.forEach { uri ->
                try {
                    val bytes=contentResolver.openInputStream(uri)?.use{it.readBytes()}?:return@forEach
                    if(!bytes.toString(Charsets.UTF_8).contains("<kml",true)) { toast("ملف غير KML تم تجاهله"); return@forEach }
                    val name=uri.lastPathSegment?.substringAfterLast('/')?.takeIf{it.endsWith(".kml",true)} ?: "batch_${System.currentTimeMillis()}.kml"
                    var dest=File(batchesDir,name)
                    if(dest.exists())dest=File(batchesDir,"${System.currentTimeMillis()}_$name")
                    dest.writeBytes(bytes); saved++
                }catch(e:Exception){toast("تعذر قراءة الملف: ${e.message}")}
            }
            toast("تمت إضافة $saved دفعة"); refreshStatus()
        } else if(requestCode==20&&resultCode==RESULT_OK&&data?.data!=null){
            try{contentResolver.openOutputStream(data.data!!)?.use{it.write(exportBytes)};toast("تم حفظ حزمة المخرجات")}catch(e:Exception){toast("خطأ حفظ: ${e.message}")}
        }
    }
    private fun allBatchFiles():List<Pair<String,ByteArray>> {
        val list=mutableListOf<Pair<String,ByteArray>>()
        assets.open("doc.kml").use{list.add("doc.kml" to it.readBytes())}
        batchesDir.listFiles()?.filter{it.isFile&&it.extension.equals("kml",true)}?.sortedBy{it.name}?.forEach{list.add(it.name to it.readBytes())}
        return list
    }
    private fun analyzeAll() {
        try {
            val batches=allBatchFiles()
            val processed=batches.map{ (name,bytes)->name to GISProcessor.process(bytes) }
            val report=buildString {
                appendLine("I-MAP GIS - تقرير تحليل الدفعات")
                appendLine("تنبيه: البيانات الحالية جزئية؛ نتائج الاتصال أولية.")
                appendLine("عدد الدفعات: ${processed.size}")
                processed.forEach{appendLine("\n[${it.first}]");appendLine(it.second.summary)}
            }
            val combinedKml=buildCombinedKml(processed)
            val csv=processed.joinToString("\n"){it.second.csv.substringAfter("\n")}
            exportBytes=zipOutput(combinedKml,csv,report)
            status.text=report
            toast("اكتمل التحليل. اضغط حفظ المخرجات.")
        }catch(e:Exception){status.text="فشل التحليل: ${e.message}";toast("خطأ: ${e.message}")}
    }
    private fun buildCombinedKml(items:List<Pair<String,GISProcessor.Result>>):String {
        val folders=items.joinToString("\n"){(batch,result)->
            val factory=javax.xml.parsers.DocumentBuilderFactory.newInstance().apply{isNamespaceAware=true}
            val doc=factory.newDocumentBuilder().parse(result.kml.byteInputStream())
            val pms=doc.getElementsByTagNameNS("*","Placemark")
            val content=buildString { for(i in 0 until pms.length) append(nodeXml(pms.item(i))) }
            "<Folder><name>${escape(batch)}</name>$content</Folder>"
        }
        return """<?xml version="1.0" encoding="UTF-8"?><kml xmlns="http://www.opengis.net/kml/2.2"><Document><name>GIS Network - Batch Merge</name><Style id="canal"><LineStyle><color>ffc07000</color><width>3</width></LineStyle></Style><Style id="drain"><LineStyle><color>ff008cff</color><width>3</width></LineStyle></Style>$folders</Document></kml>"""
    }
    private fun nodeXml(node:org.w3c.dom.Node):String {
        val tf=javax.xml.transform.TransformerFactory.newInstance().newTransformer()
        tf.setOutputProperty(javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION,"yes")
        val writer=java.io.StringWriter()
        tf.transform(javax.xml.transform.dom.DOMSource(node),javax.xml.transform.stream.StreamResult(writer))
        return writer.toString()
    }
    private fun zipOutput(kml:String,csv:String,report:String):ByteArray {
        val baos=java.io.ByteArrayOutputStream()
        ZipOutputStream(baos).use{z->
            fun put(n:String,s:String){z.putNextEntry(ZipEntry(n));z.write(s.toByteArray(Charsets.UTF_8));z.closeEntry()}
            put("doc.kml",kml);put("inventory.csv",csv);put("analysis_report.txt",report)
        }
        return baos.toByteArray()
    }
    private fun saveOutput(){
        val intent=Intent(Intent.ACTION_CREATE_DOCUMENT).apply{addCategory(Intent.CATEGORY_OPENABLE);type="application/zip";putExtra(Intent.EXTRA_TITLE,"GIS_Analysis_Bundle.zip")}
        startActivityForResult(intent,20)
    }
    private fun refreshStatus(){
        val extra=batchesDir.listFiles()?.count{it.extension.equals("kml",true)}?:0
        status.text="الدفعة الأساسية doc.kml موجودة داخل التطبيق\nدفعات إضافية مستوردة: $extra\nاضغط تحليل لتجهيز المخرجات."
    }
    private fun escape(s:String)=s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
    private fun toast(s:String)=Toast.makeText(this,s,Toast.LENGTH_LONG).show()
}
