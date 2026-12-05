package com.booksync.app

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The player's playlist for a book: one entry per *book chapter*, not per audio file.
 *
 * The PC's sync data says when each chapter of the text starts in the audio, so the
 * audio is cut at those points (and at file boundaries). That way the lock screen
 * and Android Auto show the chapter name, and "next/previous" skip by chapter, even
 * for a single 12-hour .m4b or files that don't line up with chapters.
 */
class Segment(
    val file: File,
    val startMs: Long,        // where this piece starts inside its audio file
    val endMs: Long,          // where it ends inside the file, or END for "to the end of the file"
    val globalStart: Double,  // seconds from the start of the whole book
    val globalEnd: Double,
    val chapter: Int,         // index into meta.chapters, or -1 before the first chapter
    val title: String,
) {
    companion object { const val END = Long.MIN_VALUE }
}

object Timeline {
    private val cache = ConcurrentHashMap<String, List<Segment>>()

    fun get(ctx: Context, bookId: String): List<Segment> = cache[bookId] ?: rebuild(ctx, bookId)
    fun invalidate(bookId: String) { cache.remove(bookId) }

    /** Index of the segment playing at global time t. */
    fun indexAt(segs: List<Segment>, t: Double): Int {
        var idx = 0
        for (i in segs.indices) if (segs[i].globalStart <= t + 0.001) idx = i else break
        return idx
    }

    fun rebuild(ctx: Context, bookId: String): List<Segment> {
        val meta = BookStore.meta(ctx, bookId) ?: return emptyList()
        val tracks = meta.getJSONArray("tracks")
        val offsets = BookStore.offsets(meta)
        val total = offsets.last()
        val bookTitle = meta.optString("title", "Audiobook")

        // (start time, chapter index) for each chapter the narrator reaches, in order
        val cuts = ArrayList<Pair<Double, Int>>()
        val sync = Sync.load(ctx, bookId)
        val chapters = meta.optJSONArray("chapters")
        if (sync != null && chapters != null) {
            for (i in 0 until chapters.length()) {
                var t = sync.timeOfWord(chapters.getJSONObject(i).getInt("start")) ?: break
                if (t >= total - 1.0) break
                // a chapter starting within a second of a file boundary starts on the boundary
                for (o in offsets) if (kotlin.math.abs(o - t) < 1.0) t = o
                if (cuts.isNotEmpty() && t <= cuts.last().first + 1.0) cuts[cuts.size - 1] = cuts.last().first to i
                else cuts.add(t to i)
            }
        }
        if (cuts.isEmpty() || cuts[0].first > 1.0) cuts.add(0, 0.0 to -1)
        else cuts[0] = 0.0 to cuts[0].second
        val synced = cuts.size > 1 || cuts[0].second >= 0

        val out = ArrayList<Segment>()
        for (k in 0 until tracks.length()) {
            val track = tracks.getJSONObject(k)
            val file = BookStore.audioFile(ctx, bookId, track)
            if (file.length() == 0L) continue
            val t0 = offsets[k]
            val t1 = offsets[k + 1]
            for (j in cuts.indices) {
                val from = maxOf(cuts[j].first, t0)
                val to = minOf(if (j + 1 < cuts.size) cuts[j + 1].first else total, t1)
                if (to - from < 0.05) continue
                val ch = cuts[j].second
                val title = when {
                    !synced -> track.optString("spoken").ifEmpty { track.optString("title_tag") }
                        .ifEmpty { track.optString("name", "Part ${k + 1}") }
                    ch < 0 -> bookTitle
                    else -> chapters!!.getJSONObject(ch).optString("title", "Chapter ${ch + 1}")
                }
                out.add(Segment(file, ((from - t0) * 1000).toLong(),
                    if (to >= t1 - 0.001) Segment.END else ((to - t0) * 1000).toLong(),
                    from, to, ch, title))
            }
        }
        cache[bookId] = out
        return out
    }
}
