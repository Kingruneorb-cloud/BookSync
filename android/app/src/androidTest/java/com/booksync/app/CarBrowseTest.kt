package com.booksync.app

import android.content.ComponentName
import android.graphics.BitmapFactory
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Talks to the playback service the way Android Auto does (the platform's media browser) and
 * checks what the car would list, and that picking a book or a chapter plays it. It needs a
 * book with audio and at least two chapters already on the device.
 */
@RunWith(AndroidJUnit4::class)
class CarBrowseTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext

    private fun say(s: String) = Log.i("CarBrowseTest", s)

    private fun children(browser: MediaBrowser, id: String): List<MediaBrowser.MediaItem> {
        val latch = CountDownLatch(1)
        var out: List<MediaBrowser.MediaItem> = emptyList()
        inst.runOnMainSync {
            browser.subscribe(id, object : MediaBrowser.SubscriptionCallback() {
                override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                    out = children; latch.countDown()
                }
                override fun onError(parentId: String) { latch.countDown() }
            })
        }
        assertTrue("no answer for $id", latch.await(10, TimeUnit.SECONDS))
        inst.runOnMainSync { browser.unsubscribe(id) }
        for (c in out) say("  $id > ${c.description.title} | ${c.description.subtitle} | ${c.mediaId} | " +
            "${if (c.isBrowsable) "folder" else "plays"} | ${c.description.iconUri}")
        return out
    }

    private fun waitFor(what: String, seconds: Int = 20, test: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < until) {
            if (test()) return
            Thread.sleep(200)
        }
        throw AssertionError("never happened: $what")
    }

    @Test
    fun theCarCanListBooksAndChaptersAndPlayThem() {
        // Android only lets an app start sound when it is on screen or already playing. In the car
        // Android Auto vouches for it; here the app's own screen does.
        inst.startActivitySync(android.content.Intent(ctx, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        lateinit var browser: MediaBrowser
        val connected = CountDownLatch(1)
        inst.runOnMainSync {
            browser = MediaBrowser(ctx, ComponentName(ctx, PlaybackService::class.java),
                object : MediaBrowser.ConnectionCallback() {
                    override fun onConnected() = connected.countDown()
                }, null)
            browser.connect()
        }
        assertTrue("the service did not accept the connection", connected.await(10, TimeUnit.SECONDS))
        say("root = ${browser.root}")

        // two tabs
        val tabs = children(browser, browser.root)
        assertEquals(listOf("Books", "Chapters"), tabs.map { it.description.title.toString() })
        assertTrue(tabs.all { it.isBrowsable && !it.isPlayable && it.description.iconUri != null })

        // books: each plays when chosen
        val books = children(browser, PlaybackService.BOOKS)
        assertTrue("no book with audio on this device", books.isNotEmpty())
        assertTrue(books.all { it.isPlayable && !it.isBrowsable })
        val book = books[0]
        book.description.iconUri?.let { uri ->
            assertEquals("content", uri.scheme)
            val bmp = ctx.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
            assertNotNull("the cover could not be opened", bmp)
            say("cover opens: ${bmp.width} x ${bmp.height}")
        } ?: say("this book has no cover")

        lateinit var car: MediaController
        inst.runOnMainSync { car = MediaController(ctx, browser.sessionToken) }
        car.transportControls.playFromMediaId(book.mediaId, null)
        waitFor("the book to load") { (car.queue?.size ?: 0) >= 2 && car.metadata != null }
        say("book loaded: ${car.queue!!.size} chapters in the queue, at '${car.metadata!!.description.title}'")
        waitFor("sound to start") { car.playbackState?.state == PlaybackState.STATE_PLAYING }
        val heard = car.playbackState!!.position
        waitFor("the narrator to move on") { car.playbackState!!.position > heard + 1000 }
        say("it is playing: ${car.playbackState!!.position} ms into the chapter")

        // chapters of the loaded book
        val chapters = children(browser, PlaybackService.CHAPTERS)
        assertTrue("fewer than two chapters", chapters.size >= 2)
        assertTrue(chapters.all { it.isPlayable && it.mediaId!!.startsWith(book.mediaId + "/") })

        // pick the last one: it starts at its beginning
        val pick = chapters.last()
        val index = pick.mediaId!!.substringAfter('/').toLong()
        car.transportControls.playFromMediaId(pick.mediaId, null)
        waitFor("the chosen chapter to start") {
            car.playbackState?.activeQueueItemId == index && car.metadata?.description?.title?.toString() == pick.description.title.toString()
        }
        val at = car.playbackState!!.position
        say("picked '${pick.description.title}': queue item ${car.playbackState!!.activeQueueItemId}, ${at} ms in")
        assertTrue("did not start at the chapter's beginning ($at ms)", at < 8000)
        waitFor("the chosen chapter to be heard") { car.playbackState?.state == PlaybackState.STATE_PLAYING }

        // and the first one again
        car.transportControls.playFromMediaId(chapters[0].mediaId, null)
        waitFor("the first chapter to start") { car.playbackState?.activeQueueItemId == 0L }
        say("picked '${chapters[0].description.title}': queue item 0")

        // asked for by voice
        car.transportControls.pause()
        car.transportControls.playFromSearch(book.description.title.toString(), null)
        waitFor("the spoken request to play") {
            car.playbackState?.state in listOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING)
        }
        say("voice request plays '${car.metadata?.description?.title}'")
        car.transportControls.pause()
        inst.runOnMainSync { browser.disconnect() }
    }

    /** Tell the app, as Android Auto would, whether a car is connected (see FakeCar). */
    private fun carConnected(on: Boolean) {
        ctx.contentResolver.call(android.net.Uri.parse("content://androidx.car.app.connection"), "set", if (on) "2" else "0", null)
        ctx.sendBroadcast(android.content.Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
        Thread.sleep(1500)
    }

    @Test
    fun theBookStopsWhenTheCarIsLeft() {
        inst.startActivitySync(android.content.Intent(ctx, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        lateinit var browser: MediaBrowser
        val connected = CountDownLatch(1)
        inst.runOnMainSync {
            browser = MediaBrowser(ctx, ComponentName(ctx, PlaybackService::class.java),
                object : MediaBrowser.ConnectionCallback() {
                    override fun onConnected() = connected.countDown()
                }, null)
            browser.connect()
        }
        assertTrue("the service did not accept the connection", connected.await(10, TimeUnit.SECONDS))
        val book = children(browser, PlaybackService.BOOKS)[0]
        lateinit var car: MediaController
        inst.runOnMainSync { car = MediaController(ctx, browser.sessionToken) }
        val playing = { car.playbackState?.state == PlaybackState.STATE_PLAYING }

        carConnected(false)
        carConnected(true)
        car.transportControls.playFromMediaId(book.mediaId, null)
        waitFor("sound to start") { playing() }
        Thread.sleep(2000)
        assertTrue("it stopped while the car was still connected", playing())
        say("playing in the car")

        carConnected(false)
        waitFor("the book to stop once the car has gone", 5) { car.playbackState?.state == PlaybackState.STATE_PAUSED }
        Thread.sleep(3000)
        assertTrue("it started again by itself", car.playbackState?.state == PlaybackState.STATE_PAUSED)
        say("the car went away: paused at ${car.playbackState!!.position} ms, and it stays paused")

        // with no car in the picture, playing on the phone is left alone
        car.transportControls.play()
        waitFor("sound to start again") { playing() }
        carConnected(false)
        Thread.sleep(1500)
        assertTrue("it stopped although no car had been connected", playing())
        say("playing on the phone with no car: left alone")
        car.transportControls.pause()
        inst.runOnMainSync { browser.disconnect() }
    }
}
