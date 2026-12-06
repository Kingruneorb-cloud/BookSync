package com.booksync.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Talks to the BookSync PC server. The PC is only a helper: it turns an EPUB into reader
 * pages and transcribes the audiobook to make the sync data. The phone keeps the files.
 *
 *  - download(id):  a book that was imported on the PC -> text + sync data, then the audio
 *                   (audio already on this phone is linked, not downloaded again).
 *  - sync(id):      a book whose files are on this phone -> upload the ebook (and audiobook,
 *                   if there is one), fetch the text + sync data back.
 *  - When the phone holds every audio file of a finished book, the PC is told to drop its copy.
 *
 * Progress goes out as "download" events keyed by the book's id on the phone.
 */
class Downloader(private val ctx: Context, private val emit: (String, JSONObject) -> Unit) {
    private val pool = Executors.newFixedThreadPool(3)
    private val uploads = Executors.newSingleThreadExecutor()          // one book goes to the PC at a time
    private val syncing = ConcurrentHashMap.newKeySet<String>()        // books queued or being uploaded
    private val pending = ConcurrentHashMap<String, String>()          // book id -> PC id, while the PC transcribes
    private val coverageSeen = ConcurrentHashMap<String, Double>()
    private val poller = Executors.newSingleThreadScheduledExecutor()
    private val prefs = ctx.getSharedPreferences("booksync", Context.MODE_PRIVATE)

    private val fetching = ConcurrentHashMap.newKeySet<String>()       // books being fetched without being asked
    private var rounds = 0

    /**
     * The app is on screen. Off screen the PC is not asked anything: the answers would be news
     * for nobody, and asking every few seconds (for hours, while a book plays) keeps the phone's
     * radio awake. Whatever was missed is fetched when the app is looked at again.
     */
    @Volatile var visible = false
        set(v) { field = v; if (v) { sitOut = 0; misses = 0 } }
    @Volatile private var sitOut = 0   // rounds to skip
    @Volatile private var misses = 0   // times in a row the PC did not answer

    init {
        poller.scheduleWithFixedDelay(fun() {
            if (!visible) return
            if (sitOut > 0) { sitOut--; return }
            val reached = try { pollOnce() } catch (e: Exception) { false }
            // out of reach (away from home, the PC off): ask less and less often, down to every ten minutes
            if (reached) misses = 0 else { misses = minOf(misses + 1, 7); sitOut = minOf(75, 1 shl misses) - 1 }
            if (++rounds % 40 == 0) try { autoFetch() } catch (e: Exception) { }   // about every five minutes
        }, 8, 8, TimeUnit.SECONDS)
    }

    var server: String
        get() = prefs.getString("server", "") ?: ""
        set(v) = prefs.edit().putString("server", v.trim().trimEnd('/')).apply()
    var code: String
        get() = prefs.getString("code", "") ?: ""
        set(v) = prefs.edit().putString("code", v.trim().uppercase()).apply()

    private fun base(): String {
        var b = server
        if (b.isEmpty()) throw IOException("Connect to your PC first (Get from PC).")
        if (!b.startsWith("http")) b = "http://$b"
        if (!Regex(":\\d+$").containsMatchIn(b.substringAfter("://"))) b += ":8765"
        return b
    }

    private fun open(path: String, rangeFrom: Long = 0): HttpURLConnection {
        val c = URL(base() + path).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 30000
        c.setRequestProperty("X-BookSync-Code", code)
        if (rangeFrom > 0) c.setRequestProperty("Range", "bytes=$rangeFrom-")
        check(c, path)
        return c
    }

    private fun check(c: HttpURLConnection, path: String) {
        val status = c.responseCode
        if (status == 401) throw IOException("The PC rejected the pairing code")
        if (status !in 200..299) {
            val detail = try { JSONObject(c.errorStream.bufferedReader().readText()).optString("detail") } catch (e: Exception) { "" }
            throw IOException(detail.ifEmpty { "PC answered HTTP $status for $path" })
        }
    }

    private fun progress(id: String, stage: String, fraction: Double? = null, extra: JSONObject.() -> Unit = {}) =
        emit("download", JSONObject().put("id", id).put("stage", stage)
            .apply { if (fraction != null) put("progress", fraction) }.apply(extra))

    fun listRemote() = pool.execute {
        try {
            val body = open("/api/books").inputStream.bufferedReader().readText()
            if (BookStore.applySeries(ctx, JSONArray(body))) emit("library", JSONObject())
            emit("remote", JSONObject().put("books", JSONArray(body)))
        } catch (e: Exception) {
            emit("remote", JSONObject().put("error", friendly(e)))
            return@execute
        }
        Updater.check(ctx) { open(it) } // and the app itself, if the PC holds a newer one
    }

    /** [id] is the book's id on this phone, or a PC book's id for one that isn't on the phone yet. */
    fun download(id: String, audio: Boolean = true) = pool.execute { fetch(id, audio) }

    private fun fetch(id: String, audio: Boolean): Boolean =
        try {
            val pcId = BookStore.meta(ctx, id)?.let(BookStore::pcId) ?: id
            if (pcId.isEmpty()) throw IOException("This book hasn't been sent to the PC yet.")
            progress(id, "Getting text and sync data…")
            fetchBundle(id, pcId)
            emit("library", JSONObject())
            if (audio) fetchAudio(id, pcId)
            // still being transcribed: keep following it, so the sync data arrives as it grows
            if (BookStore.meta(ctx, id)?.optString("status") in setOf("queued", "transcribing", "aligning")) pending[id] = pcId
            releaseIfComplete(id)
            emit("download", JSONObject().put("id", id).put("done", true))
            true
        } catch (e: Exception) {
            emit("download", JSONObject().put("id", id).put("error", friendly(e)))
            false
        }

    /** True on Wi-Fi or any other connection that isn't charged by the megabyte. */
    private fun unmetered(): Boolean = try {
        !(ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).isActiveNetworkMetered
    } catch (e: Exception) { false }

    /**
     * Books the server added by itself, from the folders it watches: fetch the ones this phone
     * doesn't hold yet (text, sync data and audio) without being asked, and fetch again the ones
     * that have since been filled out (an ebook that now has its audiobook, or the reverse).
     * Only when the server can be reached, which in practice means at home, and only on Wi-Fi.
     * A book deleted from the phone stays deleted.
     */
    fun autoFetch() {
        val books = prefs.getBoolean("auto_fetch", true)
        if (server.isEmpty() || code.isEmpty() || !unmetered() || (!books && !Updater.enabled(ctx))) return
        pool.execute {
            val remote = try { JSONArray(open("/api/books").inputStream.bufferedReader().readText()) }
                         catch (e: Exception) { return@execute } // away from home, or the server is off
            Updater.check(ctx) { open(it) } // the app itself, if the server holds a newer one
            if (!books) return@execute
            try { if (BookStore.applySeries(ctx, remote)) emit("library", JSONObject()) } catch (e: Exception) { }
            val mine = HashMap<String, JSONObject>()
            val list = BookStore.list(ctx)
            for (i in 0 until list.length()) list.getJSONObject(i).let { mine[BookStore.pcId(it)] = it }
            val done = prefs.getStringSet("auto_fetched", emptySet()).orEmpty()
            for (i in 0 until remote.length()) {
                val b = remote.getJSONObject(i)
                val id = b.optString("id")
                if (b.optString("origin") != "shelf" || id.isEmpty()) continue
                val have = mine[id]
                if (have == null && id in done) continue // it was here and you deleted it
                var note = "New book from your server: ${b.optString("title")}. Fetching it."
                if (have != null) {
                    val gotText = b.optInt("word_count") > 0 && have.optInt("word_count") == 0
                    val gotAudio = b.optDouble("duration", 0.0) > have.optDouble("duration", 0.0) + 1.0
                    val finished = b.optString("status") == "ready" && have.optString("status") != "ready"
                    val audioMissing = have.optInt("audio_ready") < have.optInt("track_count")
                    if (!gotText && !gotAudio && !finished && !audioMissing) { markFetched(id); continue }
                    note = when {
                        gotAudio -> "The audiobook for ${b.optString("title")} has arrived. Fetching it."
                        gotText -> "The text for ${b.optString("title")} has arrived. Fetching it."
                        else -> ""
                    }
                }
                if (!fetching.add(id)) continue
                try {
                    if (note.isNotEmpty()) emit("toast", JSONObject().put("text", note))
                    if (fetch(have?.optString("id") ?: id, audio = true)) markFetched(id)
                } finally { fetching.remove(id) }
            }
        }
    }

    private fun markFetched(pcId: String) {
        val done = HashSet(prefs.getStringSet("auto_fetched", emptySet()).orEmpty())
        if (done.add(pcId)) prefs.edit().putStringSet("auto_fetched", done).apply()
    }

    private fun fetchBundle(id: String, pcId: String) {
        val dir = BookStore.dir(ctx, id)
        val staging = File(ctx.cacheDir, "bundle-$id").apply { deleteRecursively(); mkdirs() }
        ZipInputStream(open("/api/books/$pcId/bundle").inputStream.buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val out = File(staging, e.name)
                if (!out.canonicalPath.startsWith(staging.canonicalPath)) continue // zip-slip guard
                if (e.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { zip.copyTo(it) }
            }
        }
        val fresh = JSONObject(File(staging, "meta.json").readText())
        keepPlaceAcrossReorder(id, fresh)
        // the PC's reading of the text replaces the phone's: keep the place if the word count differs
        BookStore.rescaleWords(ctx, id, BookStore.meta(ctx, id)?.optInt("word_count") ?: 0, fresh.optInt("word_count"))
        val merged = BookStore.mergeFromPc(ctx, id, pcId, fresh)
        File(staging, "meta.json").delete()
        dir.mkdirs()
        for (name in listOf("chapters", "res")) File(dir, name).deleteRecursively()
        if (!File(staging, "alignment.json").exists()) File(dir, "alignment.json").delete()
        staging.listFiles().orEmpty().forEach { f ->
            val target = File(dir, f.name)
            target.deleteRecursively()
            if (!f.renameTo(target)) f.copyRecursively(target, overwrite = true)
        }
        BookStore.writeMeta(ctx, id, merged)
        staging.deleteRecursively()
        BookStore.pruneAudio(ctx, id) // audio files that are no longer part of this book
        LibrarySync.thumbnail(ctx, id)
        Timeline.invalidate(id)
    }

    /**
     * If the audio files are now in a different order, a saved "seconds into the book" no
     * longer means the same place. Convert it to a place in the text first (using the old
     * sync data), which survives the reorder.
     */
    private fun keepPlaceAcrossReorder(id: String, new: JSONObject) {
        val old = BookStore.meta(ctx, id) ?: return
        fun order(m: JSONObject) = (m.optJSONArray("tracks") ?: JSONArray()).let { t ->
            (0 until t.length()).map { t.getJSONObject(it).optString("source_name") + t.getJSONObject(it).optLong("size") } }
        if (order(new).isEmpty() || order(old) == order(new)) return
        val pos = BookStore.position(ctx, id)
        val word = if (pos.optString("source") == "audio")
            Sync.load(ctx, id)?.wordAtTime(pos.optDouble("time", 0.0))?.takeIf { it >= 0 } ?: pos.optInt("word", 0)
        else pos.optInt("word", 0)
        BookStore.savePosition(ctx, id, word, 0.0, "text")
    }

    private fun fetchAudio(id: String, pcId: String) {
        val meta = BookStore.meta(ctx, id) ?: throw IOException("Bundle missing")
        val tracks = meta.optJSONArray("tracks") ?: JSONArray()
        File(BookStore.dir(ctx, id), "audio").mkdirs()
        for (i in 0 until tracks.length()) {
            val track = tracks.getJSONObject(i)
            if (BookStore.audioFile(ctx, id, track).length() > 0) continue
            // Already on this phone (e.g. in your audiobook player's folder)? Use it in place.
            val local = PhoneScan.find(ctx, track.optString("source_name"), track.optLong("size", 0))
            if (local != null) {
                BookStore.setLinks(ctx, id, mapOf(track.getString("file") to local.path))
                progress(id, "Using audio already on this phone ${i + 1}/${tracks.length()}")
                continue
            }
            if (meta.optBoolean("audio_released")) throw IOException(
                "\"${track.optString("source_name")}\" isn't on this phone, and the PC no longer keeps the audio. Add the audiobook folder from this phone.")
            val target = File(BookStore.dir(ctx, id), "audio/" + track.getString("file"))
            val part = File(target.path + ".part")
            var have = if (part.exists()) part.length() else 0L
            val c = open("/api/books/$pcId/audiofile/${track.getString("file")}", have)
            if (c.responseCode != 206) have = 0L // server ignored Range: start over
            val total = have + c.contentLengthLong.coerceAtLeast(0)
            c.inputStream.use { input ->
                java.io.FileOutputStream(part, have > 0).use { out ->
                    val buf = ByteArray(1 shl 16)
                    var done = have
                    var lastEmit = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 500) {
                            lastEmit = now
                            progress(id, "Audio ${i + 1}/${tracks.length()}", if (total > 0) done.toDouble() / total else 0.0)
                        }
                    }
                    out.fd.sync() // on the disk before it is called complete: a phone that dies now keeps it
                }
            }
            if (!part.renameTo(target)) throw IOException("Could not save ${target.name}")
        }
        Timeline.invalidate(id)
    }

    /**
     * The phone is where the audio lives. Once this phone verifiably holds every audio file
     * of a fully synced book, ask the PC to delete its copy (it keeps the small sync data).
     */
    private fun releaseIfComplete(id: String) {
        try {
            val meta = BookStore.meta(ctx, id) ?: return
            val pcId = BookStore.pcId(meta)
            val tracks = meta.optJSONArray("tracks") ?: return
            if (pcId.isEmpty() || tracks.length() == 0 || meta.optString("status") != "ready" || meta.optBoolean("audio_released")) return
            val files = JSONObject()
            for (i in 0 until tracks.length()) {
                val t = tracks.getJSONObject(i)
                val f = BookStore.audioFile(ctx, id, t)
                if (f.length() == 0L || (t.optLong("size", 0) > 0 && f.length() != t.optLong("size"))) return // not complete
                files.put(t.getString("file"), f.length())
            }
            val c = URL(base() + "/api/books/$pcId/release").openConnection() as HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 30000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("X-BookSync-Code", code)
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("files", files).toString().toByteArray()) }
            if (c.responseCode in 200..299) BookStore.update(ctx, id, JSONObject().put("audio_released", true))
        } catch (e: Exception) { /* the PC keeps its copy; tried again next time */ }
    }

    // ------------------------------------------------------------------ phone -> PC
    /**
     * Queue this book for the PC: its ebook and audio are uploaded (one book at a time), the
     * PC transcribes, and the sync data is fetched as it grows. Nothing is copied on the
     * phone; the audio keeps playing from where it is.
     */
    fun sync(id: String) {
        if (!syncing.add(id)) return // already queued
        progress(id, "Waiting to be sent to the PC") { put("uploading", true) }
        uploads.execute {
            try {
                val meta = BookStore.meta(ctx, id) ?: throw IOException("Book not found")
                val epub = File(meta.optString("src_epub"))
                if (!epub.isFile) throw IOException("The ebook file isn't where it was: ${meta.optString("src_epub")}")
                val audio = AudioTags.filesOf(meta).filter { it.isFile }
                if (audio.isEmpty()) throw IOException("This book has no audio files on the phone to sync.")
                progress(id, "Sending to PC", 0.0) { put("uploading", true) }
                val pcId = upload(epub, audio, meta.optString("title")) { done, total ->
                    progress(id, "Sending to PC", done.toDouble() / total) { put("uploading", true) }
                }
                progress(id, "Getting the text…")
                fetchBundle(id, pcId)
                linkLocal(id, audio)
                pending[id] = pcId
                progress(id, "Sent. Waiting for the PC to start transcribing…") { put("sent", true) }
            } catch (e: Exception) {
                emit("download", JSONObject().put("id", id).put("error", friendly(e)))
            } finally {
                syncing.remove(id)
            }
        }
    }

    /** Sync these books with the PC, but only if it is switched on and reachable right now. */
    fun autoSync(ids: List<String>) {
        if (ids.isEmpty() || server.isEmpty() || code.isEmpty()) return
        pool.execute {
            try { open("/api/books").disconnect() } catch (e: Exception) { return@execute } // PC off, away, or wrong code
            ids.forEach(::sync)
        }
    }

    /** After the app restarts: keep following books the PC is still transcribing. */
    fun resume() = pool.execute {
        val list = BookStore.list(ctx)
        for (i in 0 until list.length()) {
            val b = list.getJSONObject(i)
            val pcId = BookStore.pcId(b)
            if (pcId.isNotEmpty() && b.optInt("track_count") > 0 && b.optString("status") in setOf("queued", "transcribing", "aligning"))
                pending[b.getString("id")] = pcId
        }
    }

    /** The audio stays where it is: point each of the PC's tracks at the phone file it came from. */
    private fun linkLocal(id: String, audio: List<File>) {
        val meta = BookStore.meta(ctx, id) ?: return
        val byName = audio.groupBy { it.name }
        val tracks = meta.optJSONArray("tracks") ?: return
        val links = HashMap<String, String>()
        for (i in 0 until tracks.length()) {
            val t = tracks.getJSONObject(i)
            val candidates = byName[t.optString("source_name")].orEmpty()
            val match = candidates.firstOrNull { it.length() == t.optLong("size", -1) } ?: candidates.firstOrNull()
            if (match != null) links[t.getString("file")] = match.path
        }
        BookStore.setLinks(ctx, id, links, replace = true)
        Timeline.invalidate(id)
    }

    /** Every few seconds: ask the PC about each book it is transcribing and fetch new sync data. False = the PC did not answer. */
    private fun pollOnce(): Boolean {
        if (pending.isEmpty() || server.isEmpty()) return true
        for ((id, pcId) in pending.entries.toList()) {
            if (BookStore.meta(ctx, id) == null) { pending.remove(id); continue } // deleted meanwhile
            val m = try {
                JSONObject(open("/api/books/$pcId").inputStream.bufferedReader().readText())
            } catch (e: Exception) {
                if (e.message?.let { it.contains("HTTP 404") || it.contains("Not Found") } == true) { pending.remove(id); continue } // the PC no longer has it
                return false // PC off or out of reach: try again later
            }
            val status = m.optString("status")
            val coverage = m.optDouble("coverage", 0.0)
            if (status == "error") {
                pending.remove(id)
                emit("download", JSONObject().put("id", id).put("error", "The PC couldn't transcribe it: " + m.optString("message")))
                continue
            }
            if (status == "ready" || coverageSeen[id] != coverage) {
                coverageSeen[id] = coverage
                try { fetchBundle(id, pcId) } catch (e: Exception) { continue }
            }
            if (status == "ready") {
                pending.remove(id)
                releaseIfComplete(id)
                emit("download", JSONObject().put("id", id).put("done", true).put("message", m.optString("message")))
            } else {
                progress(id, "PC is transcribing", m.optDouble("progress", 0.0)) { put("transcribing", true) }
            }
        }
        return true
    }

    private fun upload(epub: File, audio: List<File>, title: String, progress: (Long, Long) -> Unit): String {
        val boundary = "----BookSync" + System.nanoTime()
        val total = epub.length() + audio.sumOf { it.length() }
        val c = URL(base() + "/api/books").openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 10 * 60 * 1000 // the PC parses the book before it answers
        c.doOutput = true
        c.requestMethod = "POST"
        c.setChunkedStreamingMode(1 shl 16)
        c.setRequestProperty("X-BookSync-Code", code)
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        var sent = 0L
        var lastEmit = 0L
        c.outputStream.buffered(1 shl 16).use { out ->
            fun text(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
            fun field(name: String, value: String) =
                text("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
            fun file(name: String, f: File) {
                val safe = f.name.replace("\"", "'").replace("\r", " ").replace("\n", " ")
                text("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$safe\"\r\n" +
                     "Content-Type: application/octet-stream\r\n\r\n")
                f.inputStream().use { input ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        sent += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 500) { lastEmit = now; progress(sent, total) }
                    }
                }
                text("\r\n")
            }
            field("title", title)
            file("ebook", epub)
            audio.forEach { file("audio", it) }
            text("--$boundary--\r\n")
        }
        check(c, "/api/books")
        return JSONObject(c.inputStream.bufferedReader().readText()).getString("id")
    }

    private fun friendly(e: Exception): String = when (e) {
        is java.net.ConnectException, is java.net.SocketTimeoutException, is java.net.UnknownHostException ->
            "Can't reach the PC at $server. Is BookSync running there, and are you on the same Wi-Fi?"
        else -> e.message ?: e.toString()
    }
}
