package com.booksync.app

import android.content.Context
import android.media.MediaMetadataRetriever
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What audio files say about themselves. Audiobook files nearly always carry the book's
 * title (album), author (artist), narrator (composer) and chapter number (track) in their
 * tags. File names are not trusted.
 */
object AudioTags {
    class Info(val file: File, val duration: Double, val title: String, val album: String,
               val artist: String, val narrator: String, val disc: Int, val track: Int?)

    private val NARRATED = Regex("^\\s*(?:narrated|read|performed)\\s+by[:\\s]+", RegexOption.IGNORE_CASE)

    fun read(f: File): Info {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(f.path)
            fun s(key: Int) = r.extractMetadata(key)?.trim().orEmpty()
            fun firstInt(v: String) = Regex("\\d+").find(v)?.value?.toIntOrNull()
            val narrator = s(MediaMetadataRetriever.METADATA_KEY_COMPOSER)
                .ifEmpty { s(MediaMetadataRetriever.METADATA_KEY_WRITER) }
            return Info(f,
                (s(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull() ?: 0L) / 1000.0,
                s(MediaMetadataRetriever.METADATA_KEY_TITLE),
                s(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                s(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST).ifEmpty { s(MediaMetadataRetriever.METADATA_KEY_ARTIST) },
                narrator.replace(NARRATED, ""),
                firstInt(s(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)) ?: 1,
                firstInt(s(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)))
        } catch (e: Exception) {
            return Info(f, 0.0, "", "", "", "", 1, null)
        } finally {
            try { r.release() } catch (e: Exception) { }
        }
    }

    /** The audio files a book plays from, wherever they are on the phone. */
    fun filesOf(meta: JSONObject): List<File> {
        val arr = meta.optJSONArray("src_audio_files")
        if (arr != null && arr.length() > 0) return (0 until arr.length()).map { File(arr.getString(it)) }
        return meta.optString("src_audio").takeIf { it.isNotEmpty() }?.let { PhoneScan.audioIn(File(it)) }.orEmpty()
    }

    /**
     * Make these audio files this book's tracks, playable straight away from where they are.
     * Order: track-number tags when every file has a different one, otherwise the order
     * given (natural file-name order). Once the PC has transcribed the book it corrects the
     * order from what is actually said.
     */
    fun attachAudio(ctx: Context, id: String, files: List<File>): Int {
        // The same chapter saved twice under two names ("R(10).mp3", "R(11).mp3") must not play twice:
        // two files of exactly the same size and length are the same recording.
        val infos = files.filter { it.isFile }.map(::read).distinctBy { it.file.length() to it.duration }
        if (infos.isEmpty()) return 0
        val keys = infos.map { i -> i.track?.let { i.disc * 10000 + it } }
        val ordered = if (keys.all { it != null } && keys.toSet().size == keys.size)
            infos.sortedBy { it.disc * 10000 + it.track!! } else infos
        val tracks = JSONArray()
        val links = HashMap<String, String>()
        ordered.forEachIndexed { i, info ->
            val name = "%03d.%s".format(i, info.file.extension.lowercase())
            tracks.put(JSONObject().put("file", name).put("name", info.file.nameWithoutExtension)
                .put("source_name", info.file.name).put("size", info.file.length())
                .put("duration", info.duration).put("title_tag", info.title))
            links[name] = info.file.path
        }
        val first = ordered.first()
        val meta = BookStore.meta(ctx, id) ?: return 0
        val patch = JSONObject().put("tracks", tracks).put("duration", ordered.sumOf { it.duration })
            .put("src_audio_files", JSONArray(ordered.map { it.file.path }))
        if (meta.optString("author").isEmpty() && first.artist.isNotEmpty()) patch.put("author", first.artist)
        if (meta.optString("narrator").isEmpty() && first.narrator.isNotEmpty()) patch.put("narrator", first.narrator)
        if (meta.optString("title").let { it.isEmpty() || it == "Untitled" })
            patch.put("title", first.album.ifEmpty { files.first().parentFile?.name ?: "Audiobook" })
        BookStore.update(ctx, id, patch)
        BookStore.setLinks(ctx, id, links, replace = true)
        Timeline.invalidate(id)
        return tracks.length()
    }
}
