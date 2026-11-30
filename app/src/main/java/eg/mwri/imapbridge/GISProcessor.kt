package eg.mwri.imapbridge

import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlin.math.*

object GISProcessor {
    data class Feature(val name:String, val coords:List<Pair<Double,Double>>, val raw:String)
    data class Result(val kml:String, val csv:String, val summary:String)

    fun process(bytes:ByteArray): Result {
        val factory=DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware=true
        val doc=factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        val placemarks=doc.getElementsByTagNameNS("*","Placemark")
        val features= mutableListOf<Feature>()
        for(i in 0 until placemarks.length) {
            val pm=placemarks.item(i) as? Element ?: continue
            val name=pm.getElementsByTagNameNS("*","name").let { if(it.length>0) it.item(0).textContent.trim() else "عنصر بدون اسم" }
            val lineNodes=pm.getElementsByTagNameNS("*","LineString")
            for(j in 0 until lineNodes.length) {
                val line=lineNodes.item(j) as? Element ?: continue
                val c=line.getElementsByTagNameNS("*","coordinates")
                if(c.length==0) continue
                val coords=c.item(0).textContent.trim().split(Regex("\\s+")).mapNotNull { token ->
                    val parts=token.split(",")
                    if(parts.size<2) null else {
                        val lon=parts[0].toDoubleOrNull(); val lat=parts[1].toDoubleOrNull()
                        if(lon==null||lat==null||lon !in -180.0..180.0||lat !in -90.0..90.0) null else lon to lat
                    }
                }
                if(coords.size>=2) features.add(Feature(name,coords,pm.textContent))
            }
        }
        if(features.isEmpty()) throw IllegalArgumentException("لم يتم العثور على خطوط LineString صالحة داخل KML")
        val parent=IntArray(features.size){it}
        fun root(x:Int):Int { var a=x; while(parent[a]!=a){parent[a]=parent[parent[a]];a=parent[a]};return a }
        fun join(a:Int,b:Int){val ra=root(a);val rb=root(b);if(ra!=rb)parent[rb]=ra}
        fun distance(a:Pair<Double,Double>,b:Pair<Double,Double>):Double {
            val lat=(a.second+b.second)/2.0
            val dx=(a.first-b.first)*111320.0*cos(Math.toRadians(lat))
            val dy=(a.second-b.second)*111320.0
            return sqrt(dx*dx+dy*dy)
        }
        val ends=features.flatMapIndexed { i,f -> listOf(i to f.coords.first(), i to f.coords.last()) }
        for(i in ends.indices) for(j in i+1 until ends.size) {
            if(ends[i].first!=ends[j].first && distance(ends[i].second,ends[j].second)<=2.0) join(ends[i].first,ends[j].first)
        }
        val groups=features.indices.map{root(it)}.distinct().size
        val isolated=features.indices.count { idx -> features.indices.none { it!=idx && root(it)==root(idx) } }
        val canals=features.count{isCanal(it.name,it.raw)}
        val drains=features.count{isDrain(it.name,it.raw)}
        val unknown=features.size-canals-drains
        val kmlFeatures=features.mapIndexed { idx,f ->
            val canal=isCanal(f.name,f.raw)
            val drain=isDrain(f.name,f.raw)
            val style=when { canal->"canal"; drain->"drain"; else->"unknown" }
            val folder=when { canal->"الترع"; drain->"المصارف"; else->"غير محدد" }
            val coord=f.coords.joinToString(" "){ "${it.first},${it.second},0" }
            """<Placemark><name>${xml(f.name)}</name><styleUrl>#$style</styleUrl><ExtendedData><Data name="sourceIndex"><value>${idx+1}</value></Data><Data name="pointCount"><value>${f.coords.size}</value></Data></ExtendedData><LineString><tessellate>1</tessellate><coordinates>$coord</coordinates></LineString></Placemark>"""
        }
        val kml="""<?xml version="1.0" encoding="UTF-8"?>
<kml xmlns="http://www.opengis.net/kml/2.2"><Document><name>I-MAP GIS processed batch</name>
<Style id="canal"><LineStyle><color>ffc07000</color><width>3</width></LineStyle></Style>
<Style id="drain"><LineStyle><color>ff008cff</color><width>3</width></LineStyle></Style><Style id="unknown"><LineStyle><color>ff888888</color><width>3</width></LineStyle></Style>
<Folder><name>الترع</name>${features.indices.filter{isCanal(features[it].name,features[it].raw)}.joinToString(""){kmlFeatures[it]}}</Folder>
<Folder><name>المصارف</name>${features.indices.filter{isDrain(features[it].name,features[it].raw)}.joinToString(""){kmlFeatures[it]}}</Folder><Folder><name>غير محدد - يحتاج مراجعة</name>${features.indices.filter{!isCanal(features[it].name,features[it].raw)&&!isDrain(features[it].name,features[it].raw)}.joinToString(""){kmlFeatures[it]}}</Folder>
</Document></kml>"""
        val csv=buildString {
            append("index,name,class,vertices,start_lon,start_lat,end_lon,end_lat,component\\n")
            features.forEachIndexed { i,f ->
                val cl=when { isCanal(f.name,f.raw)->"canal"; isDrain(f.name,f.raw)->"drain"; else->"unknown" }
                val a=f.coords.first();val b=f.coords.last()
                append("${i+1},\" ${f.name.replace("\"","'")}\",$cl,${f.coords.size},${a.first},${a.second},${b.first},${b.second},${root(i)+1}\\n")
            }
        }
        val summary="الخطوط: ${features.size} | ترع مبدئيًا: $canals | مصارف مؤكدة بالكلمات: $drains | غير محدد: $unknown | مجموعات اتصال أطراف (2م): $groups | عناصر منفردة: $isolated | نقاط هندسية: ${features.sumOf{it.coords.size}}"
        return Result(kml,csv,summary)
    }
    private fun isCanal(name:String,raw:String):Boolean {
        val s=(name+" "+raw).lowercase(Locale.ROOT)
        return listOf("canal","irrigation","ترعة","بحر","مسقى","مسقي","ساقية","ري").any{s.contains(it)} && !isDrain(name,raw)
    }
    private fun isDrain(name:String,raw:String):Boolean {
        val s=(name+" "+raw).lowercase(Locale.ROOT)
        return listOf("drain","drainage","مصرف","الصرف","صرف").any{s.contains(it)}
    }
    private fun xml(s:String)=s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;")
}
