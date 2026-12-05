package com.booksync.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Keeps the library and the phone's files in step, in the background.
 *
 * You manage books; this finds their files. Each run scans the phone, gives every book
 * that lacks its ebook or its audio the files that match it by title and author, and
 * (if switched on) adds every other ebook it finds as a new book. Ebooks are turned into
 * reader pages on the phone itself, so they can be read at once.
 */
object LibrarySync {
    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var lastRun = 0L
    @Volatile var loose: JSONObject = JSONObject().put("epubs", JSONArray()).put("audio", JSONArray())
        private set

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("booksync", Context.MODE_PRIVATE)
    fun autoEpubs(ctx: Context) = prefs(ctx).getBoolean("auto_epubs", false)
    private fun ignored(ctx: Context): Set<String> = prefs(ctx).getStringSet("ignored_epubs", emptySet()) ?: emptySet()

    /** An ebook the user removed must not be added again by the automatic import. */
    fun ignore(ctx: Context, path: String) {
        if (path.isEmpty()) return
        prefs(ctx).edit().putStringSet("ignored_epubs", ignored(ctx) + path).apply()
    }

    private fun refs(ctx: Context): List<Matcher.BookRef> {
        val list = BookStore.list(ctx)
        return (0 until list.length()).map { list.getJSONObject(it) }.map {
            Matcher.BookRef(it.getString("id"), it.optString("title"), it.optString("author"),
                it.optBoolean("has_text") || it.optString("src_epub").isNotEmpty(), it.optInt("track_count") > 0)
        }
    }

    /**
     * One pass. [emit] gets "library" (something changed) and "matched" (summary) events.
     * Returns the ids of books that now have both text and audio but no sync from the PC.
     */
    fun run(ctx: Context, force: Boolean, emit: (String, JSONObject) -> Unit): List<String> {
        if (!PhoneScan.hasAccess(ctx)) return emptyList()
        synchronized(lock) {
            if (running || (!force && System.currentTimeMillis() - lastRun < 30 * 60_000)) return emptyList()
            running = true
        }
        try {
            emit("scanning", JSONObject().put("on", true))
            val found = PhoneScan.scan()
            val skip = ignored(ctx)
            var a = Matcher.assign(refs(ctx), found.epubs, found.audio)
            var texts = 0; var audios = 0; var added = 0

            // 1. books already in the library get the files that match them
            for ((id, g) in a.audioFor) { if (AudioTags.attachAudio(ctx, id, g.files.map(::File)) > 0) audios++ }
            if (audios > 0) emit("library", JSONObject())
            for ((id, e) in a.epubFor) { if (attachEpub(ctx, id, File(e.path))) { texts++; emit("library", JSONObject()) } }

            // 2. optionally, every other ebook becomes a book (listed first, then prepared one by one)
            if (autoEpubs(ctx)) {
                val fresh = a.looseEpubs.filter { it.path !in skip }
                val ids = fresh.map { e ->
                    BookStore.createLocal(ctx, JSONObject().put("title", Matcher.cleanTitle(e.title))
                        .put("author", e.author).put("src_epub", e.path)) to e
                }
                if (ids.isNotEmpty()) {
                    emit("library", JSONObject())
                    // their audiobooks may be on the phone too
                    a = Matcher.assign(refs(ctx), emptyList(), found.audio)
                    for ((id, g) in a.audioFor) { if (AudioTags.attachAudio(ctx, id, g.files.map(::File)) > 0) audios++ }
                    ids.forEachIndexed { i, (id, e) ->
                        emit("scanning", JSONObject().put("on", true).put("text", "Preparing ebooks: ${i + 1} of ${ids.size}"))
                        if (attachEpub(ctx, id, File(e.path))) added++ else BookStore.delete(ctx, id) // unreadable file: don't keep an empty book
                        emit("library", JSONObject())
                    }
                }
                a = Matcher.assign(refs(ctx), found.epubs, found.audio)
            }
            loose = JSONObject()
                .put("epubs", JSONArray(a.looseEpubs.map(PhoneScan::epubJson)))
                .put("audio", JSONArray(a.looseAudio.map(PhoneScan::audioJson)))
            thumbnails(ctx)
            lastRun = System.currentTimeMillis()
            emit("library", JSONObject())
            emit("matched", JSONObject().put("texts", texts).put("audios", audios).put("added", added)
                .put("loose_epubs", a.looseEpubs.size).put("loose_audio", a.looseAudio.size))

            val list = BookStore.list(ctx)
            return (0 until list.length()).map { list.getJSONObject(it) }
                .filter { it.optBoolean("has_text") && it.optBoolean("has_audio") && !it.optBoolean("on_pc") && it.optString("src_epub").isNotEmpty() }
                .map { it.getString("id") }
        } catch (e: Exception) {
            emit("toast", JSONObject().put("text", "Couldn't scan this phone: " + (e.message ?: e.toString())))
            return emptyList()
        } finally {
            running = false
            emit("scanning", JSONObject().put("on", false))
        }
    }

    /**
     * Turn an EPUB into this book's text, on the phone. Returns false if the file can't be read
     * (DRM-protected or damaged).
     */
    fun attachEpub(ctx: Context, id: String, epub: File): Boolean {
        val dir = BookStore.dir(ctx, id)
        val staging = File(ctx.cacheDir, "parse-$id").apply { deleteRecursively(); mkdirs() }
        try {
            val r = EpubParser.parse(epub, staging)
            if (r.words.isEmpty()) return false
            val before = BookStore.meta(ctx, id) ?: return false
            for (name in listOf("chapters", "res")) {
                File(dir, name).deleteRecursively()
                val from = File(staging, name)
                if (!from.renameTo(File(dir, name))) from.copyRecursively(File(dir, name), overwrite = true)
            }
            val patch = JSONObject()
                .put("chapters", JSONArray(r.chapters.map { JSONObject().put("title", it.title).put("start", it.start).put("end", it.end) }))
                .put("toc", JSONArray(r.toc.map { JSONObject().put("title", it.title).put("word", it.word).put("level", it.level) }))
                .put("word_count", r.words.size).put("cover", r.cover).put("language", r.language)
                .put("src_epub", epub.path)
            if (before.optString("author").isEmpty() && r.author.isNotEmpty()) patch.put("author", r.author)
            val (series, index) = if (r.series.isNotEmpty()) r.series to r.seriesIndex else BookStore.seriesInTitle(r.title)
            BookStore.seriesPatch(before, series, index)?.let { p -> for (k in p.keys()) patch.put(k, p.get(k)) }
            if (before.optString("title").let { it.isEmpty() || it == "Untitled" } && r.title.isNotEmpty())
                patch.put("title", Matcher.cleanTitle(r.title))
            BookStore.rescaleWords(ctx, id, before.optInt("word_count"), r.words.size)
            BookStore.update(ctx, id, patch)
            thumbnail(ctx, id)
            return true
        } catch (e: Exception) {
            return false
        } finally {
            staging.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ small covers for the shelf
    /** A ~300 px wide copy of the cover, so a shelf of a hundred books doesn't load a hundred full-size images. */
    fun thumbnail(ctx: Context, id: String): Boolean {
        try {
            val meta = BookStore.meta(ctx, id) ?: return false
            val cover = BookStore.cover(ctx, id, meta) ?: return false
            val out = File(BookStore.dir(ctx, id), "thumb.jpg")
            if (out.exists() && out.lastModified() >= cover.lastModified()) return false
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(cover.path, bounds)
            if (bounds.outWidth <= 0) return false
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 300) sample *= 2
            val bmp = BitmapFactory.decodeFile(cover.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return false
            val w = minOf(300, bmp.width)
            val scaled = Bitmap.createScaledBitmap(bmp, w, (bmp.height * w.toDouble() / bmp.width).toInt().coerceAtLeast(1), true)
            val tmp = File(out.path + ".part")
            tmp.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            tmp.renameTo(out)
            return true
        } catch (e: Throwable) { return false } // a broken image must never stop the library loading
    }

    fun thumbnails(ctx: Context): Boolean {
        var any = false
        BookStore.root(ctx).listFiles().orEmpty().forEach { if (thumbnail(ctx, it.name)) any = true }
        return any
    }
}
