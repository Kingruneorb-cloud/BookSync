package com.booksync.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Looks books up in public catalogues. Only a book's title and author are ever sent.
 *  - Open Library (openlibrary.org): search by title/author, cover art.
 *  - Wikidata (wikidata.org): which series a book belongs to, and the series' other books in order.
 */
object Lookup {
    private const val UA = "BookSync/1.1 (Android audiobook and ebook library app)"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 20000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept", "application/json")
        if (c.responseCode !in 200..299) throw java.io.IOException("Lookup failed (HTTP ${c.responseCode})")
        return c.inputStream.bufferedReader().readText()
    }

    private fun coverUrl(coverId: Long, size: String = "L") = "https://covers.openlibrary.org/b/id/$coverId-$size.jpg"

    /** [{title, author, year, cover_url, thumb_url}] */
    fun search(query: String): JSONArray {
        val docs = JSONObject(get("https://openlibrary.org/search.json?q=${enc(query)}&limit=20" +
            "&fields=key,title,author_name,cover_i,first_publish_year,edition_count")).getJSONArray("docs")
        val out = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until docs.length()) {
            val d = docs.getJSONObject(i)
            val title = BookStore.cleanTitle(d.optString("title"))
            val author = d.optJSONArray("author_name")?.optString(0).orEmpty()
            if (title.isEmpty() || !seen.add(BookStore.titleKey(title) + "|" + author.lowercase())) continue
            val o = JSONObject().put("title", title).put("author", author)
            if (d.has("first_publish_year")) o.put("year", d.getInt("first_publish_year"))
            if (d.has("cover_i")) o.put("cover_url", coverUrl(d.getLong("cover_i"))).put("thumb_url", coverUrl(d.getLong("cover_i"), "M"))
            out.put(o)
        }
        return out
    }

    /** Best cover for a title/author, or null. */
    fun findCover(title: String, author: String): String? = try {
        var url = "https://openlibrary.org/search.json?title=${enc(title)}&limit=8&fields=title,cover_i"
        if (author.isNotEmpty()) url += "&author=${enc(author)}"
        val docs = JSONObject(get(url)).getJSONArray("docs")
        (0 until docs.length()).map { docs.getJSONObject(it) }.firstOrNull { it.has("cover_i") }
            ?.let { coverUrl(it.getLong("cover_i")) }
    } catch (e: Exception) { null }

    fun download(url: String, to: File): Boolean = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", UA)
        if (c.responseCode !in 200..299 || c.contentLengthLong in 0..999) false else {
            val tmp = File(to.path + ".part")
            c.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            tmp.length() > 1000 && tmp.renameTo(to)
        }
    } catch (e: Exception) { false }

    /**
     * The series this book is part of: [{name, books: [{title, author, pos, year}]}], books in
     * reading order. Empty if Wikidata doesn't list the book as part of a series.
     */
    fun series(title: String, author: String): JSONArray {
        val surname = author.trim().split(Regex("\\s+")).lastOrNull().orEmpty()
        val hits = JSONObject(get("https://www.wikidata.org/w/api.php?action=query&list=search&format=json&srlimit=5" +
            "&srsearch=${enc("$title $surname haswbstatement:P179")}")).getJSONObject("query").getJSONArray("search")
        val bookish = Regex("novel|book|novella|volume|story|literary|fiction|memoir|work by", RegexOption.IGNORE_CASE)
        val qid = (0 until hits.length()).map { hits.getJSONObject(it) }
            .let { all -> all.firstOrNull { bookish.containsMatchIn(it.optString("snippet")) } ?: all.firstOrNull() }
            ?.optString("title").orEmpty()
        if (!qid.matches(Regex("Q\\d+"))) return JSONArray()

        val sparql = """
            SELECT ?series ?seriesLabel ?book ?bookLabel ?ord ?authorLabel ?date WHERE {
              wd:$qid wdt:P179 ?series .
              ?book p:P179 ?st . ?st ps:P179 ?series .
              OPTIONAL { ?st pq:P1545 ?ord }
              OPTIONAL { ?book wdt:P50 ?author }
              OPTIONAL { ?book wdt:P577 ?date }
              SERVICE wikibase:label { bd:serviceParam wikibase:language "en". }
            } LIMIT 300""".trimIndent()
        val rows = JSONObject(get("https://query.wikidata.org/sparql?format=json&query=${enc(sparql)}"))
            .getJSONObject("results").getJSONArray("bindings")

        class Book(val title: String, var author: String, val pos: Double?, val year: Int?)
        val bySeries = LinkedHashMap<String, Pair<String, LinkedHashMap<String, Book>>>()
        for (i in 0 until rows.length()) {
            val r = rows.getJSONObject(i)
            fun v(k: String) = r.optJSONObject(k)?.optString("value").orEmpty()
            val label = v("bookLabel")
            if (label.isEmpty() || label.matches(Regex("Q\\d+"))) continue // no English name
            val books = bySeries.getOrPut(v("series")) { v("seriesLabel") to LinkedHashMap() }.second
            val known = books[v("book")]
            if (known == null) books[v("book")] = Book(label, v("authorLabel"), v("ord").toDoubleOrNull(), v("date").take(4).toIntOrNull())
            else if (v("authorLabel").isNotEmpty() && !known.author.contains(v("authorLabel"))) known.author += ", " + v("authorLabel")
        }
        val out = JSONArray()
        for ((name, books) in bySeries.values) {
            val sorted = books.values.sortedWith(compareBy({ it.pos ?: Double.MAX_VALUE }, { it.year ?: 9999 }))
            val arr = JSONArray()
            sorted.forEachIndexed { i, b ->
                arr.put(JSONObject().put("title", b.title).put("author", b.author.ifEmpty { author })
                    .put("pos", b.pos ?: (i + 1).toDouble()).put("year", b.year ?: JSONObject.NULL))
            }
            if (arr.length() > 1) out.put(JSONObject().put("name", name).put("books", arr))
        }
        return out
    }
}
