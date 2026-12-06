package com.booksync.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.car.app.connection.CarConnection
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject

/**
 * Plays books in the background, on the lock screen, Bluetooth and Android Auto.
 *
 * Media ids: "<bookId>" = a whole book, "<bookId>/<n>" = the n-th chapter piece of its
 * [Timeline]. Asking to play a book expands it to its chapters and resumes at the saved
 * position, which is the same position the reader uses, so the car and the page stay in
 * step. Asking to play "<bookId>/<n>" (a line under Chapters in the car) starts that chapter.
 *
 * What the car lists: two tabs, Books (every book with audio, the last one used first) and
 * Chapters (of the book that is loaded, or was last).
 */
class PlaybackService : MediaLibraryService() {
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaLibrarySession
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("booksync", Context.MODE_PRIVATE) }
    private var loadedBook = ""

    // ---- Nobody is listening any more: stop, rather than read on to the end of the book.
    // The player already pauses when Android says the sound is about to come out of the phone's
    // own speaker ("becoming noisy"). Leaving a car does not always count as that: with Android
    // Auto the sound travels inside Android Auto's own connection, not through a headset or
    // speaker Android knows as one. So two more things are watched.
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private var carType: LiveData<Int>? = null

    // ---- places (see BookStore.addPlace): the narrator's side of "where was I?"
    private var heard = 0         // ten-second stretches played since the narrator was last moved
    private var stoppedAt = 0L    // when it last stopped playing

    /** Android Auto was connected and no longer is. */
    private val carWatch = Observer<Int> { type ->
        val now = type == CarConnection.CONNECTION_TYPE_PROJECTION
        if (inCar && !now) pauseUnattended("Android Auto disconnected")
        inCar = now
    }

    /** The last headset, speaker or car the phone was connected to has gone (a car's Bluetooth,
     * say, when the car is switched off), so only the phone's own speaker is left. */
    private val outputWatch = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
            if (removed.none { it.isSink && it.type !in OWN_SPEAKERS }) return
            if (audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type !in OWN_SPEAKERS })
                pauseUnattended("what it was playing through was disconnected")
        }
    }

    // ---- sleep timer: pause after so much listening. Only time spent playing counts, so a
    // pause in the middle does not use it up. It is kept here, not on the screen, so that it
    // still works with the screen off.
    private var sleepLeft = 0L    // milliseconds of listening still to go; 0 = no timer
    private var sleepFrom = 0L    // when the present spell of playing began to count; 0 while paused
    private val sleeper = Runnable {
        sleepLeft = 0
        sleepFrom = 0
        if (player.playWhenReady) {
            Log.i("BookSync", "pausing: the sleep timer ran out")
            player.pause()
        }
    }

    private fun sleepRemaining(): Long = when {
        sleepLeft == 0L -> 0L
        sleepFrom == 0L -> sleepLeft
        else -> (sleepLeft - (android.os.SystemClock.elapsedRealtime() - sleepFrom)).coerceAtLeast(1)
    }

    private fun setSleepTimer(ms: Long) {
        handler.removeCallbacks(sleeper)
        sleepLeft = ms.coerceAtLeast(0)
        sleepFrom = 0
        if (sleepLeft > 0 && player.isPlaying) countSleep(true)
    }

    /** Start (the narrator plays) or hold (it stopped) the countdown. */
    private fun countSleep(playing: Boolean) {
        if (sleepLeft == 0L) return
        val now = android.os.SystemClock.elapsedRealtime()
        handler.removeCallbacks(sleeper)
        if (playing) {
            sleepFrom = now
            handler.postDelayed(sleeper, sleepLeft)
        } else if (sleepFrom != 0L) {
            sleepLeft = (sleepLeft - (now - sleepFrom)).coerceAtLeast(1)
            sleepFrom = 0
        }
    }

    private fun pauseUnattended(why: String) {
        if (!player.playWhenReady) return
        Log.i("BookSync", "pausing: $why")
        player.pause()
    }

    private val saver = object : Runnable {
        override fun run() {
            savePosition()
            heard++
            if (player.isPlaying) handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = this
        // Exact seeking in MP3s (index the file instead of guessing from the bitrate):
        // the text sync needs "second 4,512" to be the same sound the PC transcribed.
        // The stock MP3 reader is swapped for one that also copes with a broken length tag.
        val stock = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        val extractors = object : ExtractorsFactory {
            private fun swap(list: Array<Extractor>): Array<Extractor> =
                Array(list.size) { i -> if (list[i] is Mp3Extractor) ForgivingMp3Extractor() else list[i] }
            override fun createExtractors(): Array<Extractor> = swap(stock.createExtractors())
            override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
                swap(stock.createExtractors(uri, responseHeaders))
        }
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, extractors))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true) // pause when headphones/car disconnect
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(15_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
        player.playbackParameters = PlaybackParameters(prefs.getFloat("speed", 1f))
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(saver)
                if (isPlaying) handler.postDelayed(saver, 10_000) else savePosition()
                countSleep(isPlaying)
                val now = android.os.SystemClock.elapsedRealtime()
                if (!isPlaying) { stoppedAt = now; return }
                // A new spell of listening (the first, or after ten minutes of silence): keep where it began.
                // If it then runs on unattended, that is the way back.
                if (stoppedAt == 0L || now - stoppedAt > 10 * 60_000) bookTime()?.let { (book, t) -> BookStore.addPlace(this@PlaybackService, book, -1, t, "start") }
            }
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                // The narrator was moved (a scrubber, a chapter picked in the car, "listen from this page"):
                // keep where it was, if it had been listened to there and this is more than a nudge.
                if (reason != Player.DISCONTINUITY_REASON_SEEK && reason != Player.DISCONTINUITY_REASON_REMOVE) return
                val from = bookTime(old.mediaItem, old.mediaItemIndex, old.positionMs) ?: return
                val to = bookTime(new.mediaItem, new.mediaItemIndex, new.positionMs) ?: return
                if (from.first != to.first || kotlin.math.abs(from.second - to.second) < 60) return
                if (heard >= 3) BookStore.addPlace(this@PlaybackService, from.first, -1, from.second, "audio")
                heard = 0
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                savePosition()
                val book = mediaItem?.mediaId?.substringBefore('/').orEmpty()
                if (book.isNotEmpty() && book != loadedBook) {
                    loadedBook = book  // another book: the car's Chapters tab is now out of date
                    session.notifyChildrenChanged(CHAPTERS, chapterList(book).size, null)
                    session.notifyChildrenChanged(BOOKS, bookList().size, null)
                }
            }
            override fun onPlaybackParametersChanged(p: PlaybackParameters) {
                prefs.edit().putFloat("speed", p.speed).apply()
            }
        })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaLibrarySession.Builder(this, player, LibraryCallback())
            .setSessionActivity(open)
            .build()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build()
            .apply { setSmallIcon(R.drawable.ic_notification) })
        audio.registerAudioDeviceCallback(outputWatch, handler)
        carType = CarConnection(this).type.also { it.observeForever(carWatch) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        savePosition()
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        running = null
        savePosition()
        carType?.removeObserver(carWatch)
        audio.unregisterAudioDeviceCallback(outputWatch)
        handler.removeCallbacksAndMessages(null)
        session.release()
        player.release()
        super.onDestroy()
    }

    /** A place in the player as (book, seconds into the whole book). Null while the book's chapters aren't loaded. */
    private fun bookTime(item: MediaItem? = player.currentMediaItem, index: Int = player.currentMediaItemIndex,
                         positionMs: Long = player.currentPosition): Pair<String, Double>? {
        val id = item?.mediaId ?: return null
        if (!id.contains('/')) return null
        val book = id.substringBefore('/')
        val seg = Timeline.get(this, book).getOrNull(index) ?: return null
        return book to seg.globalStart + positionMs / 1000.0
    }

    /** Book currently loaded in the player, and the global time (seconds into the whole book). */
    private fun savePosition() {
        val item = player.currentMediaItem ?: return
        val bookId = item.mediaId.substringBefore('/')
        val segs = Timeline.get(this, bookId)
        val seg = segs.getOrNull(player.currentMediaItemIndex) ?: return
        val t = seg.globalStart + player.currentPosition / 1000.0
        // Only claim "the narrator moved" if audio actually played since the reader last moved the page.
        val pos = BookStore.position(this, bookId)
        if (pos.optString("source") == "text" && kotlin.math.abs(pos.optDouble("time") - t) < 1.0) return
        BookStore.savePosition(this, bookId, -1, t, "audio")
    }

    // ------------------------------------------------------------------ media items
    private fun byline(meta: JSONObject): String {
        val author = meta.optString("author")
        val narrator = meta.optString("narrator")
        return when {
            author.isNotEmpty() && narrator.isNotEmpty() -> "$author · read by $narrator"
            narrator.isNotEmpty() -> "Read by $narrator"
            else -> author
        }
    }

    private fun coverUri(id: String, meta: JSONObject): Uri? = CoverProvider.uri(this, id, meta)

    private fun folder(id: String, title: String, icon: Int, type: Int): MediaItem = MediaItem.Builder().setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title)
            .setArtworkUri(Uri.parse("android.resource://$packageName/drawable/" + resources.getResourceEntryName(icon)))
            .setIsBrowsable(true).setIsPlayable(false).setMediaType(type).build())
        .build()

    private fun length(seconds: Double): String {
        val m = Math.round(seconds / 60).toInt().coerceAtLeast(1)
        return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
    }

    /** The book the car's Chapters tab is about: the one in the player, else the last one used. */
    private fun currentBook(): String? =
        player.currentMediaItem?.mediaId?.substringBefore('/')?.takeIf { it.isNotEmpty() && BookStore.meta(this, it) != null }
            ?: BookStore.lastBook(this)

    /** Every book that can be listened to, the last one used first. */
    private fun bookList(): List<MediaItem> {
        val books = BookStore.list(this)
        return (0 until books.length()).map { books.getJSONObject(it) }
            .filter { it.optInt("audio_ready") > 0 }
            .map { bookItem(it.getString("id"), it) }
    }

    /** One line per chapter. A chapter that runs over two audio files is still one line. */
    private fun chapterList(bookId: String): List<MediaItem> {
        val meta = BookStore.meta(this, bookId) ?: return emptyList()
        val segs = Timeline.get(this, bookId)
        val cover = coverUri(bookId, meta)
        val book = meta.optString("title")
        val out = ArrayList<MediaItem>()
        var i = 0
        while (i < segs.size) {
            var j = i
            while (j + 1 < segs.size && segs[i].chapter >= 0 && segs[j + 1].chapter == segs[i].chapter) j++
            out.add(MediaItem.Builder().setMediaId("$bookId/$i")
                .setMediaMetadata(MediaMetadata.Builder()
                    .setTitle(segs[i].title).setArtist(length(segs[j].globalEnd - segs[i].globalStart) + " · " + book)
                    .setAlbumTitle(book).setArtworkUri(cover)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
                    .setIsBrowsable(false).setIsPlayable(true).build())
                .build())
            i = j + 1
        }
        return out
    }

    /** "Play The Way of Kings on BookSync": the book whose title the words fit best, else the last one. */
    private fun findBook(query: String): String? {
        val want = Regex("[a-z0-9]+").findAll(query.lowercase()).map { it.value }.filter { it.length > 2 }.toSet()
        val books = BookStore.list(this)
        var best: String? = null
        var bestScore = 0
        for (k in 0 until books.length()) {
            val b = books.getJSONObject(k)
            if (b.optInt("audio_ready") == 0) continue
            val words = Regex("[a-z0-9]+").findAll((b.optString("title") + " " + b.optString("author")).lowercase())
                .map { it.value }.toSet()
            val score = want.count { it in words }
            if (score > bestScore) { bestScore = score; best = b.getString("id") }
        }
        return best ?: BookStore.lastBook(this)
            ?: (0 until books.length()).map { books.getJSONObject(it) }.firstOrNull { it.optInt("audio_ready") > 0 }?.getString("id")
    }

    private fun bookItem(id: String, meta: JSONObject): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder()
            .setTitle(meta.optString("title")).setArtist(byline(meta)).setAlbumTitle(meta.optString("title"))
            .setArtworkUri(coverUri(id, meta))
            .setIsBrowsable(false).setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .build())
        .build()

    private fun chapterItems(bookId: String, segs: List<Segment>): List<MediaItem> {
        val meta = BookStore.meta(this, bookId) ?: return emptyList()
        val title = meta.optString("title")
        val cover = coverUri(bookId, meta)
        val by = byline(meta)
        return segs.mapIndexed { i, s ->
            val clip = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(s.startMs)
            if (s.endMs != Segment.END) clip.setEndPositionMs(s.endMs)
            MediaItem.Builder()
                .setMediaId("$bookId/$i")
                .setUri(Uri.fromFile(s.file))
                .setClippingConfiguration(clip.build())
                .setMediaMetadata(MediaMetadata.Builder()
                    .setTitle(s.title).setArtist(by).setAlbumTitle(title).setAlbumArtist(meta.optString("author"))
                    .setWriter(meta.optString("author")).setArtworkUri(cover)
                    .setTrackNumber(i + 1).setTotalTrackCount(segs.size)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
                    .setIsBrowsable(false).setIsPlayable(true)
                    .build())
                .build()
        }
    }

    /** Book -> its chapters, starting where you left off (reading or listening, whichever was last). */
    private fun resolveBook(bookId: String, chapter: Int? = null): MediaSession.MediaItemsWithStartPosition? {
        if (BookStore.meta(this, bookId) == null) return null
        val segs = Timeline.rebuild(this, bookId)
        if (segs.isEmpty()) return null
        if (chapter != null && chapter in segs.indices)  // a chapter chosen from the car's list: from its start
            return MediaSession.MediaItemsWithStartPosition(chapterItems(bookId, segs), chapter, 0)
        val t = startTimeFor(bookId)
        val idx = Timeline.indexAt(segs, t)
        val into = ((t - segs[idx].globalStart) * 1000).toLong().coerceAtLeast(0)
        return MediaSession.MediaItemsWithStartPosition(chapterItems(bookId, segs), idx, into)
    }

    /** If the last thing you did was read, start the narrator at the page you reached. */
    private fun startTimeFor(bookId: String): Double {
        val pos = BookStore.position(this, bookId)
        if (pos.optString("source") == "text") {
            Sync.load(this, bookId)?.timeOfWord(pos.optInt("word"))?.let { return it }
        }
        return pos.optDouble("time", 0.0)
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        private val rootItem = MediaItem.Builder().setMediaId(ROOT)
            .setMediaMetadata(MediaMetadata.Builder().setTitle("BookSync")
                .setIsBrowsable(true).setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build())
            .build()
        // folders at the top are what Android Auto shows as tabs
        private val tabs get() = listOf(
            folder(BOOKS, "Books", R.drawable.ic_tab_books, MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS),
            folder(CHAPTERS, "Chapters", R.drawable.ic_tab_chapters, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED))

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                      params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(rootItem, params))

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                   parentId: String, page: Int, pageSize: Int,
                                   params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items = when (parentId) {
                ROOT -> tabs
                BOOKS -> bookList()
                CHAPTERS -> currentBook()?.let { chapterList(it) } ?: emptyList()
                else -> emptyList()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
        }

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                               mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
            (listOf(rootItem) + tabs).firstOrNull { it.mediaId == mediaId }
                ?.let { return Futures.immediateFuture(LibraryResult.ofItem(it, null)) }
            val id = mediaId.substringBefore('/')
            val meta = BookStore.meta(this@PlaybackService, id)
                ?: return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            return Futures.immediateFuture(LibraryResult.ofItem(bookItem(id, meta), null))
        }

        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
                                     mediaItems: MutableList<MediaItem>, startIndex: Int,
                                     startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val first = mediaItems.firstOrNull()
            val id = first?.mediaId.orEmpty()
            val spoken = first?.requestMetadata?.searchQuery
            // nothing named but something asked for by voice: find it. "<book>/<n>": that chapter.
            val bookId = if (id.isEmpty() && spoken != null) findBook(spoken).orEmpty() else id.substringBefore('/')
            val resolved = resolveBook(bookId, id.substringAfter('/', "").toIntOrNull())
                ?: return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            return Futures.immediateFuture(resolved)
        }

        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
                                     mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> {
            val out = mediaItems.flatMap {
                val id = it.mediaId.substringBefore('/')
                chapterItems(id, Timeline.rebuild(this@PlaybackService, id))
            }.toMutableList()
            return Futures.immediateFuture(out)
        }

        // "Resume" from the car / Bluetooth / system media controls after the app was closed.
        override fun onPlaybackResumption(mediaSession: MediaSession, controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val last = BookStore.lastBook(this@PlaybackService)
            val resolved = last?.let { resolveBook(it) }
                ?: return Futures.immediateFailedFuture(UnsupportedOperationException("nothing to resume"))
            return Futures.immediateFuture(resolved)
        }
    }

    companion object {
        const val ROOT = "root"
        /** Android Auto is connected. The app's own screen has no reason to stay lit then. */
        @Volatile var inCar = false
            private set
        /** Where sound comes out when nothing is connected to the phone (and outputs that are not a
         * thing to listen through at all): its speakers, a phone call, screen recording. */
        private val OWN_SPEAKERS = setOf(
            AudioDeviceInfo.TYPE_UNKNOWN, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_BUS,
            24 /* TYPE_BUILTIN_SPEAKER_SAFE */, 25 /* TYPE_REMOTE_SUBMIX */)
        const val BOOKS = "books"
        const val CHAPTERS = "chapters"

        /** The service while it exists, for the app's own screen (same process, main thread). */
        private var running: PlaybackService? = null
        /** Pause after this many minutes of listening; 0 turns the timer off. False if there is no player yet. */
        fun setSleep(minutes: Double): Boolean {
            val s = running ?: return false
            s.setSleepTimer((minutes * 60_000).toLong())
            return true
        }
        /** Something is playing, or the car is connected: not the moment to restart the app. Main thread. */
        fun busy(): Boolean = inCar || running?.player?.playWhenReady == true
        /** Milliseconds of listening left on the sleep timer; 0 when it is off. */
        fun sleepLeft(): Long = running?.sleepRemaining() ?: 0L
    }
}

/**
 * Reads MP3s with exact (indexed) seeking, and falls back to constant-bitrate seeking for
 * files the indexed reader can't open. Some MP3s carry an empty "length" tag (ID3 TLEN);
 * media3's indexed reader throws NumberFormatException on those and the file never plays.
 * Such files have no bitrate table either, which in practice means a constant bitrate, so
 * the fallback seeks just as exactly.
 */
private class ForgivingMp3Extractor : Extractor {
    private var reader: Extractor = Mp3Extractor(
        Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING or Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
    private var output: ExtractorOutput? = null
    private var fellBack = false

    override fun sniff(input: ExtractorInput): Boolean = reader.sniff(input)

    override fun init(output: ExtractorOutput) {
        this.output = output
        reader.init(output)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = try {
        reader.read(input, seekPosition)
    } catch (e: NumberFormatException) {
        if (fellBack) throw e
        fellBack = true
        // nothing has been handed to the player yet: start over from the top with the plain reader
        reader = Mp3Extractor(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING).also { it.init(output!!) }
        seekPosition.position = 0
        Extractor.RESULT_SEEK
    }

    override fun seek(position: Long, timeUs: Long) = reader.seek(position, timeUs)

    override fun release() = reader.release()
}
