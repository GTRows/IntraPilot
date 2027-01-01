package ee.carlrobert.codegpt.integrations

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants

internal object WikiFiles {
    fun text(name: String, bytes: ByteArray): String {
        require(bytes.size in 1..6291456)
        return try {
            when (name.substringAfterLast('.').lowercase()) {
                "pdf" -> {
                    require(bytes.take(5).toByteArray().decodeToString() == "%PDF-")
                    Loader.loadPDF(bytes).use { document ->
                        require(!document.isEncrypted && document.currentAccessPermission.canExtractContent() &&
                            document.numberOfPages in 1..80)
                        var size = 0L
                        for (page in document.pages) {
                            page.contents.use { stream ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = stream.read(buffer)
                                    if (count < 0) break
                                    size += count
                                    require(size <= 8_000_000)
                                }
                            }
                        }
                        PDFTextStripper().getText(document)
                    }
                }
                "docx" -> office(bytes, false)
                "xlsx" -> office(bytes, true)
                else -> throw IllegalArgumentException()
            }.trim().also { require(it.isNotBlank()) }
        } catch (_: Exception) { throw IllegalArgumentException("Document unreadable") }
    }

    fun picture(bytes: ByteArray): ByteArray {
        require(bytes.size in 8..6291456)
        return try {
            MemoryCacheImageInputStream(bytes.inputStream()).use { input ->
                val reader = ImageIO.getImageReaders(input).next()
                try {
                    require(reader.formatName.lowercase() in setOf("jpeg", "png"))
                    reader.input = input
                    val w = reader.getWidth(0)
                    val h = reader.getHeight(0)
                    require(w in 1..4096 && h in 1..4096 && w.toLong() * h <= 6000000)
                    val output = ByteArrayOutputStream()
                    javax.imageio.stream.MemoryCacheImageOutputStream(output).use { memory ->
                        require(ImageIO.write(reader.read(0), "png", memory))
                    }
                    require(output.size() <= 4_194_304)
                    output.toByteArray()
                } finally { reader.dispose() }
            }
        } catch (_: Exception) { throw IllegalArgumentException("Invalid image") }
    }

    private fun office(bytes: ByteArray, workbook: Boolean): String {
        val parts = linkedMapOf<String,ByteArray>()
        val sheet = Regex("xl/worksheets/sheet[0-9]+\\.xml")
        var remaining = 8_000_000
        var count = 0
        ZipInputStream(bytes.inputStream()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                val path = entry.name
                require(++count <= 512 && !path.startsWith("/") && '\\' !in path && ".." !in path.split('/'))
                val data = input.readNBytes(remaining + 1)
                remaining -= data.size
                require(remaining >= 0)
                if (path == "word/document.xml" || path == "xl/sharedStrings.xml" || sheet.matches(path)) {
                    require(parts.put(path,data) == null)
                }
            }
        }
        val strings = mutableListOf<String>()
        val out = StringBuilder()
        val factory = XMLInputFactory.newDefaultFactory().apply {
            setProperty(XMLInputFactory.SUPPORT_DTD,false)
            setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,false)
            setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES,false)
        }
        fun parse(path: String, shared: Boolean) {
            val reader = factory.createXMLStreamReader(parts.getValue(path).inputStream())
            val item = StringBuilder()
            var type = ""
            var depth = 0
            try {
                while (reader.hasNext()) {
                    when (reader.next()) {
                        XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE -> throw IllegalArgumentException()
                        XMLStreamConstants.START_ELEMENT -> {
                            require(++depth <= 96)
                            when (reader.localName) {
                                "c" -> type = reader.getAttributeValue(null,"t").orEmpty()
                                "t","v" -> {
                                    val text = reader.elementText
                                    depth--
                                    when {
                                        shared -> item.append(text)
                                        workbook && type == "s" -> out.append(strings[text.toInt()])
                                        else -> out.append(text)
                                    }
                                    require(out.length <= 500000)
                                }
                                "br" -> out.appendLine()
                                "tab" -> out.append('\t')
                            }
                        }
                        XMLStreamConstants.END_ELEMENT -> {
                            depth--
                            when (reader.localName) {
                                "si" -> {
                                    require(strings.size < 100000)
                                    strings.add(item.toString())
                                    item.clear()
                                }
                                "p","row" -> out.appendLine()
                                "tc","c" -> out.append('\t')
                            }
                        }
                    }
                }
            } finally { reader.close() }
        }
        if (workbook) {
            if ("xl/sharedStrings.xml" in parts) parse("xl/sharedStrings.xml",true)
            for (name in parts.keys.filter(sheet::matches).sorted()) {
                out.appendLine(name.substringAfterLast('/'))
                parse(name,false)
            }
        } else parse("word/document.xml",false)
        return out.toString()
    }
}
