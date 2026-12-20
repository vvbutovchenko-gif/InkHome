package app.inkhome.data.catalog

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.*
import java.net.URLDecoder
import java.util.Base64
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

internal data class Metadata(val title: String? = null, val author: String? = null, val image: ByteArray? = null)
private const val MB = 1024 * 1024
private const val IMAGE_LIMIT = 3 * MB
private class Complete : SAXException()

private class Budget(stream: InputStream, private var left: Int) : FilterInputStream(stream) {
    override fun read(): Int {
        if (left <= 0) throw IOException("Size limit")
        return super.read().also { if (it >= 0) left-- }
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) throw IOException("Size limit")
        return super.read(b, off, minOf(len, left)).also { if (it > 0) left -= it }
    }
}

private fun parse(stream: InputStream, handler: DefaultHandler) {
    val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
    reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
    reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> throw SAXException("External entity") }
    reader.contentHandler = handler
    reader.errorHandler = handler
    try { reader.parse(InputSource(stream)) } catch (_: Complete) { }
}

private fun String.clean(): String? = trim().replace(Regex("\\s+"), " ").take(512).ifBlank { null }
private class Info(private val fb: Boolean) : DefaultHandler() {
    var title: String? = null
    var author: String? = null
    var root: String? = null
    var cover: String? = null
    var picture: ByteArray? = null
    var href: String? = null
    val paths = mutableMapOf<String,String>()
    private var titleInfo = false
    private var coverPage = false
    private var inAuthor = false
    private val parts = mutableListOf<String>()
    private var capture: String? = null
    private val text = StringBuilder()
    private var depth = 0

    override fun startElement(uri: String, local: String, q: String, a: Attributes) {
        if (++depth > 100) throw SAXException("Depth limit")
        fun collect() { capture = local; text.setLength(0) }
        if (!fb) {
            when (local) {
                "rootfile" -> if (root == null) root = a.getValue("full-path")
                "title", "creator" -> collect()
                "meta" -> if (a.getValue("name") == "cover") cover = a.getValue("content")
                "item" -> {
                    val link = a.getValue("href") ?: return
                    val id = a.getValue("id") ?: return
                    if (a.getValue("media-type")?.startsWith("image/") == true) {
                        paths[id] = link
                        if (a.getValue("properties")?.split(" ")?.contains("cover-image") == true) href = link
                        if (id.equals("cover", true) && cover == null) cover = id
                    }
                }
            }
        } else when (local) {
            "title-info" -> titleInfo = true
            "book-title" -> if (titleInfo) collect()
            "author" -> if (titleInfo && author == null) { inAuthor = true; parts.clear() }
            "first-name", "middle-name", "last-name", "nickname" -> if (inAuthor) collect()
            "coverpage" -> if (titleInfo) coverPage = true
            "image" -> if (coverPage) {
                val idx = (0 until a.length).firstOrNull { a.getLocalName(it) == "href" }
                if (idx != null) cover = a.getValue(idx).removePrefix("#")
            }
            "binary" -> if (cover != null && a.getValue("id") == cover) collect()
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (capture == null) return
        val limit = if (capture == "binary") 5 * MB else 4096
        if (length > limit - text.length) throw SAXException("Field limit")
        text.append(ch, start, length)
    }

    override fun endElement(uri: String, local: String, q: String) {
        depth--
        if (local == capture) {
            capture = null
            if (local == "binary") {
                picture = Base64.getMimeDecoder().decode(text.toString()).takeIf { it.size <= IMAGE_LIMIT }
                throw Complete()
            }
            val field = text.toString().clean()
            if (field != null) when (local) {
                "book-title", "title" -> if (title == null) title = field
                "creator" -> if (author == null) author = field
                else -> if (inAuthor && parts.size < 5) parts.add(field)
            }
        }
        if (fb) when (local) {
            "author" -> if (inAuthor) { author = parts.joinToString(" ").clean(); inAuthor = false }
            "coverpage" -> coverPage = false
            "title-info" -> { titleInfo = false; if (cover == null) throw Complete() }
        }
    }
}

internal object BookMetadata {
    // All archive paths remain in memory. No entries are extracted to the file system.
    private fun <T> fromZip(open: () -> InputStream, matches: (String) -> Boolean, consume: (InputStream) -> T): T? {
        ZipInputStream(Budget(open().buffered(), 24 * MB)).use { zip ->
            val capped = Budget(zip, 32 * MB)
            val scratch = ByteArray(16384)
            repeat(2048) {
                val file = zip.nextEntry ?: return null
                if (!file.isDirectory && matches(file.name)) return consume(capped)
                // Never let closeEntry expand an arbitrarily large skipped entry.
                while (capped.read(scratch) >= 0) { }
            }
            return null
        }
    }

    private fun resolve(base: String, relative: String): String {
        val raw = URLDecoder.decode(relative.substringBefore('#').replace("+", "%2B"), "UTF-8")
        val parts = mutableListOf<String>()
        val path = if (raw.startsWith('/')) raw else base.substringBeforeLast('/', "") + "/" + raw
        for (p in path.split('/')) when (p) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
            else -> parts.add(p)
        }
        return parts.joinToString("/")
    }

    fun read(name: String, open: () -> InputStream): Metadata {
        val file = name.lowercase()
        val info = Info(!file.endsWith(".epub"))
        fun readFb(s: InputStream) {
            try { parse(Budget(s, 12 * MB), info) }
            catch (e: Exception) { if (info.title == null && info.author == null) throw e }
        }
        when {
            file.endsWith(".fb2") -> open().buffered().use { readFb(it) }
            file.endsWith(".fb2.zip") -> fromZip(open, { it.endsWith(".fb2", true) }) { readFb(it) }
                ?: throw IOException("No FB2")
            file.endsWith(".epub") -> {
                fromZip(open, { it == "META-INF/container.xml" }) { parse(Budget(it, 128 * 1024), info) }
                val opf = info.root ?: throw IOException("No OPF")
                fromZip(open, { it == opf }) { parse(Budget(it, 2 * MB), info) } ?: throw IOException("Bad OPF")
                val link = info.href ?: info.paths[info.cover]
                if (link != null) {
                    info.picture = runCatching {
                        val path = resolve(opf, link)
                        fromZip(open, { it == path }) { Budget(it, IMAGE_LIMIT).readBytes() }
                    }.getOrNull()
                }
            }
        }
        return Metadata(info.title, info.author, info.picture)
    }
}
