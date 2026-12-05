package com.booksync.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * The phone is the home of the library. Each book is a folder filesDir/books/<id>/:
 *   meta.json       title, author, collection… plus, once the PC has synced it, chapters and tracks
 *   chapters/, res/ the text (from the PC)            -> "has text"
 *   audio/          audio downloaded from the PC
 *   links.json      track file -> an audio file elsewhere on the phone, played in place
 *   alignment.json  the sync data (from the PC)
 *   position.json, highlights.json, cover.jpg (a cover found online)
 *
 * A book can exist with nothing but a title: a placeholder for something you want to get
 * later. What it still lacks (text, audio, sync) is worked out from what is in its folder.
 */
object BookStore {
    private val lock = Any()

    /** Fields the phone owns. A fresh bundle from the PC must not wipe them. */
    private val LOCAL_KEYS = listOf("collection", "series_pos", "series_applied", "added_at", "year", "cover_local",
        "src_epub", "src_audio", "src_audio_files", "local", "wanted")

    fun root(ctx: Context) = File(ctx.filesDir, "books").apply { mkdirs() }
    fun dir(ctx: Context, id: String): File {
        require(id.matches(Regex("[a-f0-9]{12}"))) { "bad id" }
        return File(root(ctx), id)
    }

    fun newId(): String {
        val b = ByteArray(6).also { SecureRandom().nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }
    }

    // "Narrated by John Bolen" in a tag is just "John Bolen": the app adds its own "read by".
    private val NARRATED = Regex("^\\s*(?:(?:narrated|read|performed)\\s+by[:\\s]+)+", RegexOption.IGNORE_CASE)

    fun meta(ctx: Context, id: String): JSONObject? = try {
        JSONObject(File(dir(ctx, id), "meta.json").readText()).put("id", id).also { m ->
            val narrator = m.optString("narrator")
            if (narrator.isNotEmpty()) m.put("narrator", narrator.replace(NARRATED, "").trim())
        }
    } catch (e: Exception) { null }

    fun writeMeta(ctx: Context, id: String, meta: JSONObject) = synchronized(lock) {
        val d = dir(ctx, id).apply { mkdirs() }
        val tmp = File(d, "meta.tmp")
        tmp.writeText(meta.put("id", id).toString())
        tmp.renameTo(File(d, "meta.json"))
    }

    /** The PC's id for this book ("" if the PC has never seen it). */
    fun pcId(meta: JSONObject): String =
        if (meta.has("pc_id")) meta.optString("pc_id") else if (meta.optBoolean("local")) "" else meta.optString("id")

    /** A book that so far exists only on this phone: a placeholder, or one built from local files. */
    fun createLocal(ctx: Context, fields: JSONObject): String = synchronized(lock) {
        val id = newId()
        val m = JSONObject()
            .put("title", "Untitled").put("author", "").put("narrator", "")
            .put("chapters", JSONArray()).put("tracks", JSONArray())
            .put("word_count", 0).put("duration", 0.0).put("status", "local")
            .put("local", true).put("added_at", System.currentTimeMillis() / 1000.0)
        for (k in fields.keys()) m.put(k, fields.get(k))
        writeMeta(ctx, id, m)
        id
    }

    fun update(ctx: Context, id: String, patch: JSONObject) = synchronized(lock) {
        val m = meta(ctx, id) ?: return@synchronized
        for (k in patch.keys()) if (patch.isNull(k)) m.remove(k) else m.put(k, patch.get(k))
        writeMeta(ctx, id, m)
    }

    /**
     * A bundle from the PC replaces the text and sync data. Keep what belongs to the phone:
     * its own id, the collection, and audio the phone already has when the PC has none.
     */
    fun mergeFromPc(ctx: Context, id: String, pcId: String, fresh: JSONObject): JSONObject {
        val old = meta(ctx, id)
        fresh.put("pc_id", pcId)
        if (old != null) {
            for (k in LOCAL_KEYS) if (old.has(k)) fresh.put(k, old.get(k))
            if (tracks(fresh).length() == 0 && tracks(old).length() > 0) {
                fresh.put("tracks", old.getJSONArray("tracks")).put("duration", old.optDouble("duration", 0.0))
            }
            for (k in listOf("narrator", "author")) if (fresh.optString(k).isEmpty()) fresh.put(k, old.optString(k))
        }
        // when it reached this phone: now for a new book, the PC's date for one from before this was kept
        if (!fresh.has("added_at")) fresh.put("added_at",
            if (old == null) System.currentTimeMillis() / 1000.0 else fresh.optDouble("created_at", System.currentTimeMillis() / 1000.0))
        // the series the PC read from the book; from the title when the PC is older than that
        val (series, index) = if (fresh.optString("series").isNotEmpty())
            fresh.optString("series") to (if (fresh.isNull("series_index")) null else fresh.optDouble("series_index"))
        else seriesInTitle(fresh.optString("title"))
        seriesPatch(fresh, series, index)?.let { p -> for (k in p.keys()) fresh.put(k, p.get(k)) }
        return fresh
    }

    private val TITLE_SERIES = Regex(
        "[(\\[]\\s*([^()\\[\\]]+?)\\s*[,:;\u2013-]?\\s*(?:book|bk\\.?|vol\\.?|volume|part|no\\.?|#)\\s*#?\\s*(\\d+(?:\\.\\d+)?)\\s*[)\\]]\\s*$",
        RegexOption.IGNORE_CASE)

    private val TITLE_SERIES_PLAIN = Regex(
        "(?::|\\s[\u2013-])\\s*([^:()\\[\\]]+?)\\s*,?\\s+(?:book|bk\\.?|vol\\.?|volume|no\\.?|#)\\s*#?\\s*(\\d+(?:\\.\\d+)?)\\s*$",
        RegexOption.IGNORE_CASE)

    /** "The Warrior-Prophet (Prince of Nothing, Book 2)" and "A Parade of Horribles: Dungeon Crawler Carl, Book 8". */
    fun seriesInTitle(title: String): Pair<String, Double?> =
        (TITLE_SERIES.find(title) ?: TITLE_SERIES_PLAIN.find(title))
            ?.let { it.groupValues[1].trim() to it.groupValues[2].toDoubleOrNull() } ?: ("" to null)

    /**
     * The series a book names for itself fills an empty collection, once: [meta] gets it only
     * if it has no collection and this series wasn't offered before, so that taking a book out
     * of its collection by hand sticks. Null when there is nothing to change.
     */
    fun seriesPatch(meta: JSONObject, series: String, index: Double?): JSONObject? {
        if (series.isEmpty() || meta.optString("series_applied") == series) return null
        val p = JSONObject().put("series_applied", series)
        if (meta.optString("collection").isEmpty()) {
            p.put("collection", series)
            if (index != null) p.put("series_pos", index)
        }
        return p
    }

    /**
     * The PC's list of books names their series: file the books already on this phone under
     * them, without fetching anything again. True if any book changed.
     */
    fun applySeries(ctx: Context, remote: JSONArray): Boolean {
        val named = HashMap<String, JSONObject>()
        for (i in 0 until remote.length()) remote.getJSONObject(i).let { named[it.optString("id")] = it }
        var changed = false
        for (d in root(ctx).listFiles().orEmpty()) {
            val m = (try { meta(ctx, d.name) } catch (e: Exception) { null }) ?: continue
            val r = named[pcId(m)] ?: continue
            val p = seriesPatch(m, r.optString("series"), if (r.isNull("series_index")) null else r.optDouble("series_index")) ?: JSONObject()
            // a book that came over as "Unknown" takes the name the PC has since worked out for it
            for (k in listOf("title", "author")) {
                if (m.optString(k).isNotEmpty() && Matcher.real(m.optString(k)).isEmpty() && r.optString(k) != m.optString(k)) p.put(k, Matcher.real(r.optString(k)))
            }
            if (p.length() == 0) continue
            update(ctx, d.name, p)
            changed = changed || p.has("collection") || p.has("title") || p.has("author")
        }
        return changed
    }

    private fun links(ctx: Context, id: String): JSONObject = try {
        JSONObject(File(dir(ctx, id), "links.json").readText())
    } catch (e: Exception) { JSONObject() }

    fun setLinks(ctx: Context, id: String, map: Map<String, String>, replace: Boolean = false) = synchronized(lock) {
        val d = dir(ctx, id).apply { mkdirs() }
        val all = if (replace) JSONObject() else links(ctx, id)
        map.forEach { (k, v) -> all.put(k, v) }
        File(d, "links.json").writeText(all.toString())
    }

    fun audioFile(ctx: Context, id: String, track: JSONObject): File {
        val name = track.getString("file")
        val own = File(dir(ctx, id), "audio/$name")
        if (own.length() > 0) return own
        val linked = links(ctx, id).optString(name, "")
        if (linked.isNotEmpty()) File(linked).let { if (it.exists()) return it }
        return own
    }

    private fun tracks(meta: JSONObject): JSONArray = meta.optJSONArray("tracks") ?: JSONArray()

    /** Seconds from the start of the book at which each track begins (+ total at the end). */
    fun offsets(meta: JSONObject): DoubleArray {
        val t = tracks(meta)
        val out = DoubleArray(t.length() + 1)
        for (i in 0 until t.length()) out[i + 1] = out[i] + t.getJSONObject(i).optDouble("duration", 0.0)
        return out
    }

    fun audioReady(ctx: Context, id: String, meta: JSONObject): Int {
        val t = tracks(meta)
        // an empty file is one whose download was cut off (the phone lost power before it was saved)
        return (0 until t.length()).count { audioFile(ctx, id, t.getJSONObject(it)).length() > 0 }
    }

    fun cover(ctx: Context, id: String, meta: JSONObject): File? {
        val name = meta.optString("cover", "")
        if (name.isNotEmpty()) File(dir(ctx, id), "res/$name").let { if (it.exists()) return it }
        return File(dir(ctx, id), "cover.jpg").takeIf { it.exists() }
    }

    /** Every book, most recently used first, with what it has and what it lacks. */
    fun list(ctx: Context): JSONArray {
        val items = root(ctx).listFiles().orEmpty().mapNotNull { d ->
            val m = try { meta(ctx, d.name) } catch (e: Exception) { null } ?: return@mapNotNull null
            val trackCount = tracks(m).length()
            val ready = audioReady(ctx, d.name, m)
            m.put("has_text", (m.optJSONArray("chapters")?.length() ?: 0) > 0)
            m.put("track_count", trackCount)
            m.put("audio_ready", ready)
            m.put("has_audio", trackCount > 0 && ready == trackCount)
            m.put("has_sync", File(d, "alignment.json").exists())
            m.put("has_cover", cover(ctx, d.name, m) != null)
            m.put("has_thumb", File(d, "thumb.jpg").exists())
            m.remove("src_audio_files")
            m.put("on_pc", pcId(m).isNotEmpty())
            m.put("position", position(ctx, d.name))
            m.remove("chapters"); m.remove("toc"); m.remove("tracks")
            m
        }.sortedByDescending {
            maxOf(it.getJSONObject("position").optDouble("at", 0.0), it.optDouble("added_at", 0.0))
        }
        return JSONArray(items)
    }

    fun position(ctx: Context, id: String): JSONObject = synchronized(lock) {
        try { JSONObject(File(dir(ctx, id), "position.json").readText()) }
        catch (e: Exception) { JSONObject().put("word", 0).put("time", 0.0).put("source", "text").put("at", 0.0) }
    }

    /** source = "text" (you moved the page) or "audio" (the narrator moved). word < 0 = unknown. */
    fun savePosition(ctx: Context, id: String, word: Int, time: Double, source: String) = synchronized(lock) {
        val d = dir(ctx, id)
        if (!d.exists()) return@synchronized
        val old = position(ctx, id)
        val p = JSONObject()
            .put("word", if (word >= 0) word else old.optInt("word", 0))
            .put("time", time).put("source", source)
            .put("at", System.currentTimeMillis() / 1000.0)
        val tmp = File(d, "position.tmp")
        tmp.writeText(p.toString())
        tmp.renameTo(File(d, "position.json"))
        ctx.getSharedPreferences("booksync", Context.MODE_PRIVATE).edit().putString("last_book", id).apply()
    }

    fun highlights(ctx: Context, id: String): String = synchronized(lock) {
        try { File(dir(ctx, id), "highlights.json").readText() } catch (e: Exception) { "[]" }
    }

    fun saveHighlights(ctx: Context, id: String, json: String) = synchronized(lock) {
        val d = dir(ctx, id)
        if (!d.exists()) return@synchronized
        JSONArray(json) // refuse anything that isn't a JSON list
        val tmp = File(d, "highlights.tmp")
        tmp.writeText(json)
        tmp.renameTo(File(d, "highlights.json"))
    }

    // ---- places: where the page or the narrator was before a jump, and where listening began
    fun places(ctx: Context, id: String): String = synchronized(lock) {
        try { File(dir(ctx, id), "places.json").readText() } catch (e: Exception) { "[]" }
    }

    private fun writePlaces(ctx: Context, id: String, list: List<JSONObject>) {
        val d = dir(ctx, id)
        val tmp = File(d, "places.tmp")
        tmp.writeText(JSONArray(list).toString())
        tmp.renameTo(File(d, "places.json"))
    }

    private fun placeList(ctx: Context, id: String): List<JSONObject> =
        try { JSONArray(places(ctx, id)).let { a -> (0 until a.length()).map(a::getJSONObject) } } catch (e: Exception) { emptyList() }

    /**
     * Remember a place in the book. kind: "page" (the page that was being read before a jump),
     * "audio" (where the narrator was before it was moved), "start" (where a spell of listening
     * began). word < 0 or time < 0 = not known. A place close to one already kept replaces it,
     * and only the latest few are kept.
     */
    fun addPlace(ctx: Context, id: String, word: Int, time: Double, kind: String) = synchronized(lock) {
        if (!dir(ctx, id).exists() || (word < 0 && time < 0)) return@synchronized
        val kept = placeList(ctx, id).filterNot { p ->
            (word >= 0 && p.optInt("word", -1) >= 0 && kotlin.math.abs(p.getInt("word") - word) < 120) ||
                (time >= 0 && p.optDouble("time", -1.0) >= 0 && kotlin.math.abs(p.getDouble("time") - time) < 45)
        } + JSONObject().put("word", word).put("time", time).put("kind", kind).put("at", System.currentTimeMillis() / 1000.0)
        val starts = kept.filter { it.optString("kind") == "start" }.takeLast(5)
        val jumps = kept.filter { it.optString("kind") != "start" }.takeLast(12)
        writePlaces(ctx, id, (starts + jumps).sortedBy { it.optDouble("at") })
    }

    fun removePlace(ctx: Context, id: String, at: Double) = synchronized(lock) {
        if (dir(ctx, id).exists()) writePlaces(ctx, id, placeList(ctx, id).filterNot { kotlin.math.abs(it.optDouble("at") - at) < 0.002 })
    }

    fun lastBook(ctx: Context): String? =
        ctx.getSharedPreferences("booksync", Context.MODE_PRIVATE).getString("last_book", null)
            ?.takeIf { meta(ctx, it) != null }

    fun titleKey(title: String): String = Matcher.titleKey(title)
    fun cleanTitle(title: String): String = Matcher.cleanTitle(title)

    /**
     * The text was re-read and now has a different number of words (the PC's copy replacing
     * the phone's, say). Keep the reading place and highlights at the same spot in proportion.
     */
    fun rescaleWords(ctx: Context, id: String, oldCount: Int, newCount: Int) = synchronized(lock) {
        if (oldCount <= 0 || newCount <= 0 || oldCount == newCount) return@synchronized
        val k = newCount.toDouble() / oldCount
        fun scale(w: Int) = (w * k).toInt().coerceIn(0, newCount - 1)
        val pos = position(ctx, id)
        if (pos.optInt("word") > 0) savePosition(ctx, id, scale(pos.optInt("word")), pos.optDouble("time", 0.0), pos.optString("source", "text"))
        try {
            val hl = JSONArray(highlights(ctx, id))
            for (i in 0 until hl.length()) hl.getJSONObject(i).let { it.put("start", scale(it.optInt("start"))).put("end", scale(it.optInt("end"))) }
            if (hl.length() > 0) saveHighlights(ctx, id, hl.toString())
        } catch (e: Exception) { }
    }

    /**
     * Delete downloaded audio that is no longer one of the book's tracks (for example the
     * second copies from an import that stored every file twice). Only files inside
     * BookSync's own folder for this book are ever removed. Returns the bytes freed.
     */
    fun pruneAudio(ctx: Context, id: String): Long {
        val meta = meta(ctx, id) ?: return 0
        val t = tracks(meta)
        val wanted = (0 until t.length()).map { t.getJSONObject(it).optString("file") }.toSet()
        var freed = 0L
        File(dir(ctx, id), "audio").listFiles().orEmpty().forEach { f ->
            if (f.isFile && f.name.removeSuffix(".part") !in wanted) { freed += f.length(); f.delete() }
        }
        return freed
    }

    /** Removes BookSync's copy only. Linked audio files that were already on the phone are left alone. */
    fun delete(ctx: Context, id: String) { dir(ctx, id).deleteRecursively() }
}
