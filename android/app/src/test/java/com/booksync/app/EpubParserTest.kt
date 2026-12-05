package com.booksync.app

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The phone's EPUB parser must number words exactly as the PC's parser does, because the
 * PC's sync data refers to words by number.
 *
 * tests/dump_parser_cases.py runs the PC parser over some EPUBs and writes what it produced
 * into a folder; point BOOKSYNC_PARSER_CASES at that folder and this test parses the same
 * EPUBs with the phone's code and compares everything: every word, every chapter boundary,
 * the contents list, and the page HTML itself.
 */
class EpubParserTest {
    @Test fun matchesThePcParser() {
        val root = System.getenv("BOOKSYNC_PARSER_CASES")?.let(::File)
        assumeTrue("set BOOKSYNC_PARSER_CASES to run", root != null && root.isDirectory)
        val cases = root!!.listFiles { f -> File(f, "book.epub").exists() }!!.sortedBy { it.name }
        assumeTrue(cases.isNotEmpty())
        for (case in cases) {
            val out = File(case, "phone").apply { deleteRecursively(); mkdirs() }
            val r = EpubParser.parse(File(case, "book.epub"), out)
            fun lines(name: String) = File(case, name).readText(Charsets.UTF_8).split("\n").let { if (it.last().isEmpty()) it.dropLast(1) else it }

            val expectedWords = lines("words.txt")
            val words = r.words.map(EpubParser::normalize)
            val firstDiff = (0 until minOf(words.size, expectedWords.size)).firstOrNull { words[it] != expectedWords[it] }
            assertEquals("${case.name}: first differing word index (phone='${firstDiff?.let { r.words[it] }}', pc='${firstDiff?.let { expectedWords[it] }}')", null, firstDiff)
            assertEquals("${case.name}: word count", expectedWords.size, words.size)

            assertEquals("${case.name}: chapters", lines("chapters.tsv"), r.chapters.map { "${it.title}\t${it.start}\t${it.end}" })
            assertEquals("${case.name}: contents", lines("toc.tsv"), r.toc.map { "${it.title}\t${it.word}\t${it.level}" })
            assertEquals("${case.name}: title/author/cover", lines("meta.txt"), listOf(r.title, r.author, r.cover))
            for (i in r.chapters.indices) {
                val name = "%04d.html".format(i)
                assertEquals("${case.name}: page $name", File(case, "chapters/$name").readText(Charsets.UTF_8), File(out, "chapters/$name").readText(Charsets.UTF_8))
            }
            println("${case.name}: ${words.size} words, ${r.chapters.size} chapters, ${r.toc.size} contents entries identical to the PC parser")
        }
    }
}
