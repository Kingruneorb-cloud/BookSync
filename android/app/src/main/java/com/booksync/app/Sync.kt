package com.booksync.app

import android.content.Context
import org.json.JSONObject
import java.io.File

/** One timestamp per book word (from the PC's alignment), same maths as the reader's JS. */
class Sync(private val times: DoubleArray, val first: Int, val last: Int) {

    /** Audio time for a book word, or null if that part isn't transcribed yet. */
    fun timeOfWord(w: Int): Double? {
        if (w > last) return null
        if (w < first) return 0.0 // front matter: start of the audiobook
        for (i in w..last) if (!times[i].isNaN()) return times[i]
        return null
    }

    /** Book word being spoken at time t, or -1 before the text starts. */
    fun wordAtTime(t: Double): Int {
        if (t < times[first] - 0.05) return -1
        var best = first
        var lo = first
        var hi = last
        // times has gaps (NaN), so walk a binary search over the known entries only
        while (lo <= hi) {
            var mid = (lo + hi) ushr 1
            var probe = mid
            while (probe <= hi && times[probe].isNaN()) probe++
            if (probe > hi) { hi = mid - 1; continue }
            mid = probe
            if (times[mid] <= t) { best = mid; lo = mid + 1 } else hi = mid - 1
        }
        return best
    }

    companion object {
        fun load(ctx: Context, bookId: String): Sync? = try {
            val a = JSONObject(File(BookStore.dir(ctx, bookId), "alignment.json").readText())
            if (a.isNull("first")) null else {
                val arr = a.getJSONArray("times")
                val t = DoubleArray(arr.length()) { if (arr.isNull(it)) Double.NaN else arr.getDouble(it) }
                Sync(t, a.getInt("first"), a.getInt("last"))
            }
        } catch (e: Exception) { null }
    }
}
