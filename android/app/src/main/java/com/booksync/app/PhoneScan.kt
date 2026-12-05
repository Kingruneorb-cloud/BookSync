package com.booksync.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Looks through the phone's shared storage for ebooks (.epub) and audiobooks.
 *
 * An audiobook is not "a folder": chapter files in one folder are one audiobook, the same
 * audiobook copied to two places counts once, disc folders are joined, and one folder
 * holding several albums is split. [Matcher.group] decides that from what is read here.
 */
object PhoneScan {
    private val AUDIO = setOf("mp3", "m4b", "m4a", "aac", "ogg", "opus", "flac", "wav", "mp4")
    private val SKIP = setOf("android", "dcim", "pictures", "ringtones", "notifications", "alarms", "recordings")
    private const val MIN_BOOK_BYTES = 8L * 1024 * 1024

    class Audio(val path: String, val name: String, val size: Long)
    class Found(val epubs: List<Matcher.Epub>, val audio: List<Matcher.AudioGroup>)

    @Volatile private var audioIndex: List<Audio>? = null
    @Volatile var last: Found? = null
        private set

    fun hasAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Opens Android's "All files access" screen for this app (the user flips the switch). */
    fun requestAccess(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + activity.packageName)))
            } catch (e: Exception) {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            activity.requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 2)
        }
    }

    private fun isAudio(f: File) = f.extension.lowercase() in AUDIO
    private fun natural(files: List<File>) = files.sortedWith(compareBy(Matcher.NaturalOrder) { it.name })

    private fun walk(dir: File, depth: Int, visit: (File, List<File>) -> Unit) {
        if (depth > 8) return
        val entries = dir.listFiles() ?: return
        val files = entries.filter { it.isFile }
        if (files.isNotEmpty()) visit(dir, files)
        for (d in entries) {
            if (!d.isDirectory || d.name.startsWith(".")) continue
            if (depth == 0 && d.name.lowercase() in SKIP) continue
            walk(d, depth + 1, visit)
        }
    }

    // What a file said last time, kept for as long as it has the same size and date. Opening every
    // ebook and reading every audiobook's tags is nearly all the work of a scan, and between two
    // scans almost nothing has changed.
    private val epubSeen = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Pair<String, String>>>()
    private val tagsSeen = java.util.concurrent.ConcurrentHashMap<String, Pair<String, AudioTags.Info>>()
    private fun stamp(f: File) = "${f.length()}/${f.lastModified()}"
    private fun epubMeta(f: File): Pair<String, String> =
        epubSeen[f.path]?.takeIf { it.first == stamp(f) }?.second ?: EpubParser.metadata(f).also { epubSeen[f.path] = stamp(f) to it }
    private fun tags(f: File): AudioTags.Info =
        tagsSeen[f.path]?.takeIf { it.first == stamp(f) }?.second ?: AudioTags.read(f).also { tagsSeen[f.path] = stamp(f) to it }

    fun scan(): Found {
        val epubs = ArrayList<Matcher.Epub>()
        val dirs = ArrayList<Matcher.AudioDir>()
        val index = ArrayList<Audio>()
        walk(Environment.getExternalStorageDirectory(), 0) { dir, files ->
            for (f in files) if (f.extension.equals("epub", true)) {
                val (title, author) = epubMeta(f) // the book's own title, not the file name
                epubs.add(Matcher.Epub(f.path, title.ifEmpty { Matcher.cleanName(f.nameWithoutExtension) }, author, f.length()))
            }
            val audio = natural(files.filter(::isAudio))
            if (audio.isEmpty()) return@walk
            audio.forEach { index.add(Audio(it.path, it.name, it.length())) }
            if (audio.sumOf { it.length() } < MIN_BOOK_BYTES && audio.none { it.extension.equals("m4b", true) }) return@walk
            val first = tags(audio.first())
            val lastTags = if (audio.size > 1) tags(audio.last()) else first
            fun asDir(album: String, of: List<File>, tags: AudioTags.Info) = Matcher.AudioDir(dir.path, dir.name,
                dir.parent.orEmpty(), album, tags.artist, tags.narrator, tags.title, of.map { it.path to it.length() })
            if (Matcher.titleKey(first.album) == Matcher.titleKey(lastTags.album)) {
                dirs.add(asDir(first.album, audio, first))
            } else { // several books' files in one folder: split them by album tag
                val infos = audio.map(::tags)
                for ((album, part) in infos.groupBy { it.album }) dirs.add(asDir(album, part.map { it.file }, part.first()))
            }
        }
        audioIndex = index
        return Found(epubs, Matcher.group(dirs)).also { last = it }
    }

    fun epubJson(e: Matcher.Epub): JSONObject = JSONObject().put("path", e.path)
        .put("name", File(e.path).nameWithoutExtension).put("title", e.title).put("author", e.author).put("size", e.size)

    fun audioJson(g: Matcher.AudioGroup): JSONObject = JSONObject().put("path", g.folders.first())
        .put("name", File(g.folders.first()).name).put("title", g.title).put("author", g.author)
        .put("narrator", g.narrator).put("files", g.files.size).put("size", g.size).put("copies", g.copies)

    /** {epubs:[…], folders:[…]} for picking a book's files by hand. */
    fun toJson(found: Found): JSONObject = JSONObject()
        .put("epubs", JSONArray(Matcher.dedupeEpubs(found.epubs).map(::epubJson)))
        .put("folders", JSONArray(found.audio.map(::audioJson)))

    /** The audiobook that starts in this folder (as grouped by the last scan), or just the folder's files. */
    fun audioFilesFor(folder: String): List<File> =
        last?.audio?.firstOrNull { it.folders.first() == folder }?.files?.map(::File) ?: audioIn(File(folder))

    /** Audio files in a folder (and its subfolders, for "CD 1 / CD 2" layouts), in natural name order. */
    fun audioIn(folder: File): List<File> {
        val out = ArrayList<File>()
        walk(folder, 1) { _, files -> out.addAll(natural(files.filter(::isAudio))) }
        return out
    }

    /** A file already on the phone with this exact size (and, ideally, name), if any. */
    fun find(ctx: Context, name: String, size: Long): File? {
        if (size <= 0 || !hasAccess(ctx)) return null
        val index = audioIndex ?: run { scan(); audioIndex.orEmpty() }
        // Same name and size is the sure match. Names often differ between PC and phone
        // ("R(1).mp3" after a browser download), and two different audio files of exactly
        // the same byte size are vanishingly unlikely, so size + file type is accepted too.
        val ext = name.substringAfterLast('.', "").lowercase()
        val hit = index.firstOrNull { it.size == size && it.name.equals(name, true) }
            ?: index.firstOrNull { it.size == size && size > 1_000_000 && it.name.substringAfterLast('.', "").lowercase() == ext }
        return hit?.let { File(it.path) }?.takeIf { it.exists() }
    }
}
