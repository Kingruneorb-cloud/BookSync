package com.booksync.app

import java.text.Normalizer

/**
 * Decides which files on the phone belong to which book in the library.
 *
 * The book is the unit you manage (like a show in a media manager); ebook files and audio
 * files are matched to it in the background (like episodes). This object only decides;
 * it touches no files, so it is plain JVM code and is tested on a desktop.
 *
 *  - [group]  turns folders of audio into audiobooks: identical copies in two places
 *             count once, and "CD 1 / CD 2" sibling folders of one album are joined.
 *  - [assign] pairs ebooks and audiobooks with books by title (and author when known).
 */
object Matcher {
    class BookRef(val id: String, val title: String, val author: String, val hasText: Boolean, val hasAudio: Boolean)
    class Epub(val path: String, val title: String, val author: String, val size: Long)

    /** One folder's audio for one album, as found on disk. files = (path, size) in playing order. */
    class AudioDir(val path: String, val name: String, val parentPath: String, val album: String, val artist: String,
                   val narrator: String, val firstTitle: String, val files: List<Pair<String, Long>>)

    /** One audiobook: what [AudioDir]s add up to once copies and parts are sorted out. */
    class AudioGroup(val title: String, val author: String, val narrator: String, val files: List<String>,
                     val size: Long, val folders: List<String>, val copies: Int, val texts: List<String>)

    class Assignment(val epubFor: Map<String, Epub>, val audioFor: Map<String, AudioGroup>,
                     val looseEpubs: List<Epub>, val looseAudio: List<AudioGroup>)

    private val ARTICLES = setOf("the", "a", "an")
    private val SUBTITLE_NOISE = setOf("book", "volume", "vol", "part", "a", "an", "the", "novel")

    /** Catalogues add things like "(The Prince of Nothing, Book 3)" after the title. */
    private val STAND_INS = setOf("unknown", "untitled", "unknown author", "unknown title", "no title", "no author", "none", "n/a", "no data")

    /** A title or author as written, or "" for what a converter puts when it knows neither ("Unknown"). */
    fun real(text: String): String =
        text.trim().let { if (it.lowercase().trim(' ', '[', ']', '(', ')', '<', '>', '.', '-', '_') in STAND_INS) "" else it }

    /** A file's name as a title: "The_Western_Sea" -> "The Western Sea". */
    fun cleanName(stem: String): String = stem.replace(Regex("[_.]+"), " ").replace(Regex("\\s+"), " ").trim()

    fun cleanTitle(title: String): String =
        title.replace(Regex("\\s*[(\\[][^)\\]]*[)\\]]\\s*$"), "").trim().ifEmpty { title.trim() }

    /** "The Warrior-Prophet" and "warrior prophet" are the same book. */
    fun titleKey(title: String): String = titleTokens(cleanTitle(title)).joinToString("")

    fun tokens(s: String): List<String> {
        val plain = Normalizer.normalize(s, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "").lowercase()
        return plain.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
    }

    private fun titleTokens(s: String): List<String> = tokens(s).let { if (it.size > 1 && it[0] in ARTICLES) it.drop(1) else it }

    private fun containsSeq(hay: List<String>, needle: List<String>): Boolean {
        if (needle.isEmpty() || needle.size > hay.size) return false
        for (i in 0..hay.size - needle.size) {
            var ok = true
            for (j in needle.indices) if (hay[i + j] != needle[j]) { ok = false; break }
            if (ok) return true
        }
        return false
    }

    /** Name words worth comparing: "Erikson, Steven" and "Steven Erikson" share both. */
    private fun nameWords(author: String) = tokens(author).filter { it.length >= 3 }.toSet()

    private fun authorsCompatible(a: String, b: String): Boolean {
        val x = nameWords(a); val y = nameWords(b)
        return x.isEmpty() || y.isEmpty() || x.any { it in y }
    }

    /**
     * How well [title]/[author] is named by the given texts (a tag, a folder name, a file
     * name…). 0 = not this book. A title has to appear as whole words in order; very short
     * titles ("It", "Dune") also need the author's name nearby, or they match everything.
     */
    fun score(title: String, author: String, texts: List<String>, otherAuthor: String): Int {
        if (!authorsCompatible(author, otherAuthor)) return 0
        val hay = texts.map(::tokens).filter { it.isNotEmpty() }
        if (hay.isEmpty()) return 0
        val clean = cleanTitle(title)
        val full = titleTokens(clean)
        if (full.isEmpty()) return 0
        val authorWords = nameWords(author)
        val authorNear = authorWords.isNotEmpty() &&
            (hay.any { h -> authorWords.any { it in h } } || nameWords(otherAuthor).any { it in authorWords })
        fun strong(needle: List<String>) = needle.size >= 2 || needle.joinToString("").length >= 5

        val needles = ArrayList<List<String>>()
        needles.add(full)
        val cut = Regex("\\s*[:\\u2014\\u2013]\\s*|\\s+-\\s+").split(clean, 2)
        if (cut.size == 2) {
            val main = titleTokens(cut[0])
            val sub = titleTokens(cut[1])
            if (main.size >= 2 || (main.size == 1 && main[0].length >= 6 && authorNear)) needles.add(main)
            if (sub.size >= 2 && sub[0] !in SUBTITLE_NOISE) needles.add(sub)
        }
        var best = 0
        for (n in needles) {
            if (!hay.any { containsSeq(it, n) }) continue
            if (!strong(n) && !authorNear) continue
            best = maxOf(best, n.size * 10 + n.joinToString("").length)
        }
        return if (best == 0) 0 else best + if (authorNear) 5 else 0
    }

    private fun score(book: BookRef, e: Epub): Int =
        maxOf(score(book.title, book.author, listOf(e.title), e.author),   // the book's title inside the ebook's
              score(e.title, e.author, listOf(book.title), book.author))   // or the other way round

    private fun score(book: BookRef, g: AudioGroup): Int = score(book.title, book.author, g.texts, g.author)

    // ------------------------------------------------------------------ audio folders -> audiobooks
    private fun signature(d: AudioDir) = d.files.map { it.second }.sorted().joinToString(",")
    private fun bestTitle(d: AudioDir) = d.album.ifEmpty { if (d.files.size == 1 && d.firstTitle.isNotEmpty()) d.firstTitle else d.name }
    private fun rank(path: String) = (if (path.contains("audiobook", ignoreCase = true)) 0 else 1) * 100000 + path.length

    fun group(dirs: List<AudioDir>): List<AudioGroup> {
        // 1. identical copies (same title, same file sizes) in different places count once
        val byCopy = LinkedHashMap<String, MutableList<AudioDir>>()
        for (d in dirs) byCopy.getOrPut(titleKey(bestTitle(d)) + "|" + signature(d)) { ArrayList() }.add(d)
        class Unique(val dir: AudioDir, val copies: Int)
        val unique = byCopy.values.map { same -> Unique(same.minByOrNull { rank(it.path) }!!, same.size) }

        // 2. sibling folders holding different parts of one album ("CD 1", "CD 2") are one audiobook
        val out = ArrayList<AudioGroup>()
        val byAlbum = LinkedHashMap<String, MutableList<Unique>>()
        for (u in unique) {
            val key = if (u.dir.album.isEmpty()) "solo|" + u.dir.path + "|" + signature(u.dir)
                      else u.dir.parentPath + "|" + titleKey(u.dir.album)
            byAlbum.getOrPut(key) { ArrayList() }.add(u)
        }
        for (parts in byAlbum.values) {
            val sorted = parts.sortedWith(compareBy(NaturalOrder) { it.dir.name })
            val first = sorted.first().dir
            val files = sorted.flatMap { it.dir.files }
            val parentName = first.parentPath.substringAfterLast('/')
            val texts = LinkedHashSet<String>()
            for (p in sorted) { texts.add(p.dir.album); texts.add(p.dir.name); texts.add(p.dir.firstTitle) }
            if (first.files.size == 1) texts.add(first.files[0].first.substringAfterLast('/').substringBeforeLast('.'))
            if (sorted.size > 1) texts.add(parentName)
            out.add(AudioGroup(
                title = if (sorted.size > 1 && first.album.isEmpty()) parentName else bestTitle(first),
                author = first.artist, narrator = first.narrator,
                files = files.map { it.first }, size = files.sumOf { it.second },
                folders = sorted.map { it.dir.path }, copies = sorted.maxOf { it.copies },
                texts = texts.filter { it.isNotEmpty() }))
        }
        return out
    }

    // ------------------------------------------------------------------ files -> books
    fun assign(books: List<BookRef>, epubs: List<Epub>, audio: List<AudioGroup>): Assignment {
        val epubFor = HashMap<String, Epub>()
        val audioFor = HashMap<String, AudioGroup>()
        val looseEpubs = ArrayList<Epub>()
        val looseAudio = ArrayList<AudioGroup>()

        // Each file goes to the book that names it best. A file whose book already has that
        // part is simply "owned" (not offered as something new).
        val epubBids = HashMap<String, MutableList<Pair<Int, Epub>>>()
        for (e in epubs) {
            val best = books.map { it to score(it, e) }.filter { it.second > 0 }.maxByOrNull { it.second }
            if (best == null) looseEpubs.add(e) else epubBids.getOrPut(best.first.id) { ArrayList() }.add(best.second to e)
        }
        val audioBids = HashMap<String, MutableList<Pair<Int, AudioGroup>>>()
        for (g in audio) {
            val best = books.map { it to score(it, g) }.filter { it.second > 0 }.maxByOrNull { it.second }
            if (best == null) looseAudio.add(g) else audioBids.getOrPut(best.first.id) { ArrayList() }.add(best.second to g)
        }
        for (b in books) {
            if (!b.hasText) epubBids[b.id]?.maxWithOrNull(compareBy({ it.first }, { it.second.size }))?.let { epubFor[b.id] = it.second }
            if (!b.hasAudio) audioBids[b.id]?.maxWithOrNull(compareBy({ it.first }, { it.second.size }))?.let { audioFor[b.id] = it.second }
        }
        return Assignment(epubFor, audioFor, dedupeEpubs(looseEpubs), looseAudio)
    }

    /** The same book as two .epub files is one book. */
    fun dedupeEpubs(epubs: List<Epub>): List<Epub> {
        val seen = LinkedHashMap<String, Epub>()
        for (e in epubs) {
            val key = titleKey(e.title) + "|" + nameWords(e.author).sorted().joinToString(" ")
            if (key !in seen) seen[key] = e
        }
        return seen.values.toList()
    }

    /** "Track 2" before "Track 10". */
    object NaturalOrder : Comparator<String> {
        private val parts = Regex("\\d+|\\D+")
        override fun compare(a: String, b: String): Int {
            val x = parts.findAll(a.lowercase()).map { it.value }.toList()
            val y = parts.findAll(b.lowercase()).map { it.value }.toList()
            for (i in 0 until minOf(x.size, y.size)) {
                val p = x[i]; val q = y[i]
                val c = if (p[0].isDigit() && q[0].isDigit()) p.toBigInteger().compareTo(q.toBigInteger()) else p.compareTo(q)
                if (c != 0) return c
            }
            return x.size - y.size
        }
    }
}
