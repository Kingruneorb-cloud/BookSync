package com.booksync.app

import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.File
import java.text.Normalizer
import java.util.zip.ZipFile

/**
 * Turns an EPUB into reader pages on the phone, so an ebook can be read without the PC.
 *
 * This is a line-for-line port of the PC's parser (app/books.py): every word shown is
 * wrapped in a <w> element and the n-th <w> of the book is "word n". The two must count
 * words the same way, because the PC's sync data refers to words by that number.
 * (tests/…/EpubParserTest compares the two on real books.)
 *
 * Plain JVM code on purpose: no Android classes, so it can be tested on a desktop.
 */
object EpubParser {
    class Chapter(val title: String, val start: Int, val end: Int)
    class TocEntry(val title: String, val word: Int, val level: Int)
    class Result(val title: String, val author: String, val language: String, val cover: String,
                 val chapters: List<Chapter>, val toc: List<TocEntry>, val words: List<String>,
                 val series: String = "", val seriesIndex: Double? = null)

    // Python's \s for text: ASCII whitespace plus the Unicode spaces (no-break space etc).
    private const val WS = "\\s\\u001C-\\u001F\\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000"
    private val TOKEN = Regex("[$WS]+|[\\u2014\\u2013]|--")
    private val SPACES = Regex("[$WS]+")
    private val KEEP = setOf("p", "div", "section", "article", "h1", "h2", "h3", "h4", "h5", "h6",
        "em", "i", "strong", "b", "u", "small", "sup", "sub", "br", "hr", "blockquote", "ul", "ol", "li",
        "span", "img", "pre", "code", "figure", "figcaption", "table", "thead", "tbody", "tr", "td", "th",
        "dl", "dt", "dd", "cite", "q", "abbr")
    private val DROP = setOf("script", "style", "head", "title", "meta", "link", "noscript", "iframe", "object")
    private val VOID = setOf("br", "hr", "img")
    private val HEADINGS = listOf("h1", "h2", "h3")
    private val COVER_EXT = setOf(".jpg", ".jpeg", ".png", ".webp", ".gif")

    /** Lowercase, strip accents and punctuation: "Don’t!" -> "dont". Same as books.normalize. */
    fun normalize(word: String): String {
        val sb = StringBuilder()
        for (ch in Normalizer.normalize(word, Normalizer.Form.NFKD)) {
            val type = Character.getType(ch)
            if (type == Character.NON_SPACING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt()) continue
            sb.append(ch)
        }
        return sb.toString().lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
    }

    private fun squeeze(s: String) = s.split(SPACES).filter { it.isNotEmpty() }.joinToString(" ")
    private fun escText(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun escAttr(s: String) = escText(s).replace("\"", "&quot;").replace("'", "&#x27;")
    private fun dirname(p: String) = p.substringBeforeLast('/', "")

    private fun unquote(s: String): String {
        if ('%' !in s) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val hex = if (c == '%' && i + 2 < s.length + 0 && i + 2 <= s.length - 1 + 0) s.substring(i + 1, i + 3).toIntOrNull(16) else null
            if (hex != null) { out.write(hex); i += 3 } else { out.write(c.toString().toByteArray(Charsets.UTF_8)); i++ }
        }
        return out.toString("UTF-8")
    }

    /** posixpath.normpath(posixpath.join(dir, rel)) */
    private fun join(dir: String, rel: String): String {
        val raw = if (rel.startsWith("/")) rel else if (dir.isEmpty()) rel else "$dir/$rel"
        val parts = ArrayList<String>()
        for (p in raw.split('/')) {
            when {
                p.isEmpty() || p == "." -> {}
                p == ".." -> if (parts.isNotEmpty() && parts.last() != "..") parts.removeAt(parts.size - 1) else if (!raw.startsWith("/")) parts.add("..")
                else -> parts.add(p)
            }
        }
        val joined = parts.joinToString("/")
        return if (raw.startsWith("/")) "/$joined" else joined.ifEmpty { "." }
    }

    private fun local(e: Element) = e.tagName().substringAfterLast(':').lowercase()
    private fun allText(e: Element): String {
        val parts = ArrayList<String>()
        fun walk(n: Node) { if (n is TextNode) parts.add(n.wholeText) else n.childNodes().forEach(::walk) }
        walk(e)
        return squeeze(parts.joinToString(" "))
    }

    private class Builder {
        val words = ArrayList<String>()
        val chapters = ArrayList<Chapter>()
        val pages = ArrayList<String>()          // html of each kept chapter
        val toc = ArrayList<TocEntry>()
        var headings = ArrayList<TocEntry>()     // h1-h3 seen while rendering the current document

        fun wrap(text: String, out: StringBuilder) {
            var last = 0
            fun word(s: String) { if (s.isNotEmpty()) { words.add(s); out.append("<w>").append(escText(s)).append("</w>") } }
            for (m in TOKEN.findAll(text)) {
                word(text.substring(last, m.range.first))
                out.append(escText(m.value))
                last = m.range.last + 1
            }
            word(text.substring(last))
        }

        fun addChapter(title0: String, html: String, start: Int) {
            val end = words.size
            val seen = headings
            headings = ArrayList()
            if (end == start && "<img" !in html) return // empty page (cover wrapper, blank page)
            val title = title0.ifEmpty { "Section ${chapters.size + 1}" }
            chapters.add(Chapter(title, start, end))
            pages.add(html)
            toc.add(TocEntry(title, start, 1))
            val key = normalize(title)
            for (h in seen) {
                val hk = normalize(h.title)
                val same = hk == key || key.contains(hk)
                if (h.title.isNotEmpty() && !(same && h.word - start < 30))
                    toc.add(TocEntry(h.title.take(120), h.word, if (h.level < 3) 2 else 3))
            }
        }
    }

    private fun parseDoc(text: String): Element {
        fun body(d: Document) = d.allElements.firstOrNull { it.normalName() == "body" } ?: d
        val xml = body(Jsoup.parse(text, "", Parser.xmlParser()))
        // EPUB pages should be XHTML. If one isn't (an unclosed <br> swallowing the page), read it as loose HTML.
        val broken = xml.allElements.any { it.normalName() in VOID && it.childNodeSize() > 0 }
        return if (broken) body(Jsoup.parse(text, "", Parser.htmlParser())) else xml
    }

    private fun clean(root: Element, resolveImg: (String) -> String) {
        fun nodes(n: Node, out: ArrayList<Node>) { n.childNodes().forEach { out.add(it); nodes(it, out) } }
        ArrayList<Node>().also { nodes(root, it) }.filterIsInstance<Comment>().forEach { it.remove() }
        root.allElements.filter { it !== root && it.normalName() in DROP }.forEach { it.remove() }
        for (svg in root.allElements.filter { it !== root && it.normalName() == "svg" }) {
            if (svg.parent() == null) continue
            val image = svg.allElements.firstOrNull { it !== svg && it.normalName() == "image" }
            val href = image?.let { it.attr("xlink:href").ifEmpty { it.attr("href") } }.orEmpty()
            if (href.isNotEmpty()) svg.replaceWith(Element("img").attr("src", href)) else svg.remove()
        }
        for (t in root.allElements.filter { it !== root }) {
            if (t.parent() == null) continue
            val name = t.normalName()
            if (name !in KEEP) { t.unwrap(); continue }
            val src = if (name == "img") resolveImg(t.attr("src")) else ""
            val alt = t.attr("alt")
            if (name == "img" && src.isEmpty()) { t.remove(); continue }
            t.clearAttributes()
            if (name == "img") t.attr("src", src).attr("alt", alt)
        }
    }

    private val ASCII_BLANK = Regex("[ \n\t\u000C\r]+")

    private fun render(node: Element, b: Builder, out: StringBuilder, pre: Boolean = false) {
        for (child in node.childNodes()) {
            if (child is TextNode) {
                // The PC's HTML reader squeezes blank runs between tags to one newline or space
                // (except inside <pre>); do the same so the pages come out identical.
                val t = child.wholeText
                b.wrap(if (!pre && ASCII_BLANK.matches(t)) (if (t.contains('\n')) "\n" else " ") else t, out)
            } else if (child is Element) {
                val name = child.normalName()
                if (name in HEADINGS) b.headings.add(TocEntry(allText(child), b.words.size, name[1] - '0'))
                val attrs = if (name == "img") " src=\"${escAttr(child.attr("src"))}\" alt=\"${escAttr(child.attr("alt"))}\"" else ""
                val keep = pre || name == "pre"
                if (name in VOID) {
                    render(child, b, StringBuilder(), keep) // counts any words inside, as the PC does
                    out.append('<').append(name).append(attrs).append('>')
                } else {
                    out.append('<').append(name).append(attrs).append('>')
                    render(child, b, out, keep)
                    out.append("</").append(name).append('>')
                }
            }
        }
    }

    private fun firstHeading(root: Element): String {
        for (name in HEADINGS) {
            val h = root.allElements.firstOrNull { it !== root && it.normalName() == name } ?: continue
            val text = allText(h)
            if (text.isNotEmpty()) return text.take(120)
        }
        return ""
    }

    /** Title and author only (fast; for listing files). */
    fun metadata(epub: File): Pair<String, String> = try {
        ZipFile(epub).use { zip -> readOpf(zip).let { it.title to it.author } }
    } catch (e: Exception) { "" to "" }

    private class Opf(val title: String, val author: String, val language: String, val spine: List<String>,
                      val nav: String?, val ncx: String?, val cover: String?,
                      val series: String, val seriesIndex: Double?)

    private fun read(zip: ZipFile, name: String) = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }

    private fun readOpf(zip: ZipFile): Opf {
        val container = Jsoup.parse(String(read(zip, "META-INF/container.xml"), Charsets.UTF_8), "", Parser.xmlParser())
        val opfPath = container.allElements.first { local(it) == "rootfile" }.attr("full-path")
        val opf = Jsoup.parse(String(read(zip, opfPath), Charsets.UTF_8), "", Parser.xmlParser())
        val opfDir = dirname(opfPath)
        var title = ""; var author = ""; var language = ""
        val manifest = HashMap<String, String>()
        val spineIds = ArrayList<String>()
        var tocId: String? = null; var nav: String? = null; var coverId: String? = null; var coverHref: String? = null
        val calibre = HashMap<String, String>()                       // calibre:series, calibre:series_index
        val collections = LinkedHashMap<String, String>()             // EPUB 3: belongs-to-collection
        val refined = HashMap<String, HashMap<String, String>>()      // ...and what refines each
        for (el in opf.allElements) {
            when (local(el)) {
                "title" -> if (title.isEmpty()) title = Matcher.real(el.text())
                "creator" -> if (author.isEmpty()) author = Matcher.real(el.text())
                "language" -> if (language.isEmpty()) language = el.text().trim()
                "meta" -> when {
                    el.attr("name") == "cover" -> coverId = el.attr("content")
                    el.attr("name").startsWith("calibre:series") -> calibre[el.attr("name")] = el.attr("content").trim()
                    el.attr("property") == "belongs-to-collection" -> collections[el.attr("id")] = el.text().trim()
                    el.attr("property") in setOf("group-position", "collection-type") ->
                        refined.getOrPut(el.attr("refines").trimStart('#')) { HashMap() }[el.attr("property")] = el.text().trim()
                }
                "item" -> {
                    val href = join(opfDir, unquote(el.attr("href")))
                    manifest[el.attr("id")] = href
                    val props = el.attr("properties").split(' ')
                    if ("nav" in props) nav = href
                    if ("cover-image" in props) coverHref = href
                }
                "spine" -> tocId = el.attr("toc").ifEmpty { null }
                "itemref" -> if (el.attr("linear") != "no") spineIds.add(el.attr("idref"))
            }
        }
        var series = calibre["calibre:series"].orEmpty()
        var index = calibre["calibre:series_index"]?.toDoubleOrNull()
        if (series.isEmpty() && collections.isNotEmpty()) {  // a "series" collection if one says so, else the first
            val cid = collections.keys.firstOrNull { refined[it]?.get("collection-type") == "series" } ?: collections.keys.first()
            if ((refined[cid]?.get("collection-type") ?: "series") == "series") {
                series = collections[cid].orEmpty(); index = refined[cid]?.get("group-position")?.toDoubleOrNull()
            }
        }
        return Opf(title, author, language, spineIds.mapNotNull { manifest[it] }, nav, tocId?.let { manifest[it] },
            coverHref ?: coverId?.let { manifest[it] }, series, index)
    }

    /** spine file -> chapter title from the book's own table of contents */
    private fun tocTitles(zip: ZipFile, opf: Opf): Map<String, String> {
        val titles = LinkedHashMap<String, String>()
        try {
            if (opf.nav != null) {
                val doc = Jsoup.parse(String(read(zip, opf.nav), Charsets.UTF_8), "", Parser.xmlParser())
                val navs = doc.allElements.filter { it.normalName() == "nav" }
                val nav = navs.firstOrNull { it.attr("epub:type") == "toc" } ?: navs.firstOrNull()
                for (a in nav?.allElements?.filter { it.normalName() == "a" }.orEmpty()) {
                    val href = join(dirname(opf.nav), unquote(a.attr("href").substringBefore('#')))
                    val text = allText(a)
                    if (text.isNotEmpty() && href !in titles) titles[href] = text
                }
            } else if (opf.ncx != null) {
                val doc = Jsoup.parse(String(read(zip, opf.ncx), Charsets.UTF_8), "", Parser.xmlParser())
                for (np in doc.allElements.filter { it.tagName().endsWith("navPoint") }) {
                    val label = np.allElements.firstOrNull { it.tagName().endsWith("text") }?.wholeText().orEmpty()
                    val content = np.allElements.firstOrNull { it.tagName().endsWith("content") } ?: continue
                    val href = join(dirname(opf.ncx), unquote(content.attr("src").substringBefore('#')))
                    if (label.isNotEmpty() && href !in titles) titles[href] = squeeze(label)
                }
            }
        } catch (e: Exception) { /* a broken contents list just means headings are used instead */ }
        return titles
    }

    /** Writes chapters/NNNN.html and res/… into [outDir] and returns what was found. */
    fun parse(epub: File, outDir: File): Result {
        val b = Builder()
        val chaptersDir = File(outDir, "chapters").apply { deleteRecursively(); mkdirs() }
        val resDir = File(outDir, "res").apply { deleteRecursively(); mkdirs() }
        ZipFile(epub).use { zip ->
            val opf = readOpf(zip)
            val names = zip.entries().asSequence().map { it.name }.toHashSet()
            val titles = tocTitles(zip, opf)
            var cover = ""
            if (opf.cover != null && opf.cover in names) {
                val ext = "." + opf.cover.substringAfterLast('.', "").lowercase()
                if (ext in COVER_EXT) { cover = "cover$ext"; File(resDir, cover).writeBytes(read(zip, opf.cover)) }
            }
            for (href in opf.spine) {
                if (href !in names) continue
                val docDir = dirname(href)
                val resolve = fun(src: String): String {
                    if (src.isEmpty() || src.startsWith("http:") || src.startsWith("https:") || src.startsWith("data:"))
                        return if (src.startsWith("data:")) src else ""
                    val full = join(docDir, unquote(src))
                    if (full !in names) return ""
                    val safe = full.replace(Regex("[^\\p{L}\\p{N}_.\\-]"), "_")
                    val target = File(resDir, safe)
                    if (!target.exists()) target.writeBytes(read(zip, full))
                    return "res/$safe"
                }
                val body = parseDoc(String(read(zip, href), Charsets.UTF_8))
                clean(body, resolve)
                val title = titles[href] ?: firstHeading(body)
                val start = b.words.size
                val html = StringBuilder()
                render(body, b, html)
                b.addChapter(title, html.toString(), start)
            }
            b.pages.forEachIndexed { i, html -> File(chaptersDir, "%04d.html".format(i)).writeText(html, Charsets.UTF_8) }
            return Result(opf.title, opf.author, opf.language, cover, b.chapters, b.toc, b.words, opf.series, opf.seriesIndex)
        }
    }
}
