package com.booksync.app

import com.booksync.app.Matcher.AudioDir
import com.booksync.app.Matcher.BookRef
import com.booksync.app.Matcher.Epub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** File names, tags and titles taken from the user's phone (see the screenshots in the project notes). */
class MatcherTest {
    private fun dir(path: String, album: String = "", artist: String = "", sizes: List<Long>, firstTitle: String = "") =
        AudioDir(path, path.substringAfterLast('/'), path.substringBeforeLast('/'), album, artist, "Kevin Orton", firstTitle,
            sizes.mapIndexed { i, s -> "$path/file$i.mp3" to s })

    private val ordeal = "6. R. Scott Bakker - The Great Ordeal - Aspect Emperor Bk 3 UA 1@64.22m"

    @Test fun sameAudiobookInTwoFoldersCountsOnce() {
        val groups = Matcher.group(listOf(
            dir("/storage/emulated/0/Download/Second Apocalypse/$ordeal", sizes = listOf(611_000_000)),
            dir("/storage/emulated/0/Audiobooks/Second Apocalypse/$ordeal", sizes = listOf(611_000_000))))
        assertEquals(1, groups.size)
        assertEquals(2, groups[0].copies)
        assertTrue("prefers the Audiobooks folder", groups[0].folders[0].contains("/Audiobooks/"))
    }

    @Test fun chapterFilesAreOneBookAndDiscFoldersAreJoined() {
        val groups = Matcher.group(listOf(
            dir("/sd/Audiobooks/Dune/CD 2", album = "Dune", artist = "Frank Herbert", sizes = listOf(50, 60, 70)),
            dir("/sd/Audiobooks/Dune/CD 10", album = "Dune", artist = "Frank Herbert", sizes = listOf(51, 61)),
            dir("/sd/Audiobooks/Dune/CD 1", album = "Dune", artist = "Frank Herbert", sizes = listOf(40, 41)),
            dir("/sd/Audiobooks/R", album = "The Darkness That Comes Before", artist = "R. Scott Bakker", sizes = List(19) { 30_000_000L + it })))
        assertEquals(2, groups.size)
        val dune = groups.first { it.title == "Dune" }
        assertEquals(7, dune.files.size)
        assertEquals(listOf("CD 1", "CD 2", "CD 10"), dune.folders.map { it.substringAfterLast('/') })
        assertEquals(19, groups.first { it.title.startsWith("The Darkness") }.files.size)
    }

    @Test fun filesFindTheirBooks() {
        val books = listOf(
            BookRef("b1", "The Darkness That Comes Before", "R. Scott Bakker", hasText = false, hasAudio = false),
            BookRef("b2", "The Warrior Prophet", "R. Scott Bakker", hasText = false, hasAudio = false),
            BookRef("b3", "The Great Ordeal", "R. Scott Bakker", hasText = false, hasAudio = false),
            BookRef("b4", "Deadhouse Gates", "Steven Erikson", hasText = false, hasAudio = false),
            BookRef("b5", "It", "Stephen King", hasText = false, hasAudio = false))
        val epubs = listOf(
            Epub("/sd/Books/(Prince of Nothing Book 1) R. Scott Bakker - Prince of Nothing 1 The Darkness that Comes Before-Overlook Press (2008).epub",
                "Darkness That Comes Before", "R. Scott Bakker", 1_000_000),
            Epub("/sd/Books/dg.epub", "Deadhouse Gates: Book Two of The Malazan Book of the Fallen (The Malazan Book of the Fallen, Book 2)", "Erikson, Steven", 2_000_000),
            Epub("/sd/Books/other.epub", "Bring It On", "A. Writer", 500_000))
        val audio = Matcher.group(listOf(
            dir("/sd/Download/Second Apocalypse/$ordeal", sizes = listOf(611_000_000)),
            dir("/sd/Audiobooks/Second Apocalypse/$ordeal", sizes = listOf(611_000_000)),
            dir("/sd/Audiobooks/R", album = "The Darkness That Comes Before", artist = "R. Scott Bakker", sizes = List(19) { 30_000_000L + it }),
            dir("/sd/Music/Album", album = "With It All", artist = "Some Band", sizes = listOf(9_000_000, 9_000_001))))
        val a = Matcher.assign(books, epubs, audio)
        assertEquals("/sd/Books/dg.epub", a.epubFor["b4"]?.path)
        assertTrue(a.epubFor["b1"]!!.path.contains("Overlook"))
        assertEquals(19, a.audioFor["b1"]!!.files.size)
        assertEquals(1, a.audioFor["b3"]!!.files.size)
        assertNull("no files for The Warrior Prophet", a.audioFor["b2"])
        assertNull(a.epubFor["b2"])
        assertNull("'It' must not grab every title containing the word", a.epubFor["b5"])
        assertNull(a.audioFor["b5"])
        assertEquals(listOf("Bring It On"), a.looseEpubs.map { it.title })
        assertEquals(listOf("With It All"), a.looseAudio.map { it.title })
    }

    @Test fun aBookThatAlreadyHasItsPartsTakesNothingNew() {
        val books = listOf(BookRef("b1", "Darkness That Comes Before", "R. Scott Bakker", hasText = true, hasAudio = true))
        val a = Matcher.assign(books,
            listOf(Epub("/sd/a.epub", "The Darkness That Comes Before", "R. Scott Bakker", 1)),
            Matcher.group(listOf(dir("/sd/Audiobooks/R", album = "The Darkness That Comes Before", artist = "R. Scott Bakker", sizes = listOf(5, 6)))))
        assertTrue(a.epubFor.isEmpty() && a.audioFor.isEmpty())
        assertTrue("its files are not offered as new books either", a.looseEpubs.isEmpty() && a.looseAudio.isEmpty())
    }

    @Test fun differentAuthorsAreDifferentBooks() {
        assertEquals(0, Matcher.score("The Stand", "Stephen King", listOf("The Stand"), "Somebody Else"))
        assertTrue(Matcher.score("The Stand", "Stephen King", listOf("The Stand"), "King, Stephen") > 0)
        assertEquals("same title with and without the article", Matcher.titleKey("The Warrior-Prophet (Prince of Nothing, Book 2)"), Matcher.titleKey("warrior prophet"))
    }

    @Test fun twoEpubFilesOfOneBookAreOneBook() {
        val out = Matcher.dedupeEpubs(listOf(Epub("/a.epub", "Gardens of the Moon", "Steven Erikson", 1),
            Epub("/b.epub", "Gardens Of The Moon", "Erikson, Steven", 2), Epub("/c.epub", "Memories of Ice", "Steven Erikson", 3)))
        assertEquals(2, out.size)
    }
}
