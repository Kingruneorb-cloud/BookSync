package com.booksync.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.webkit.WebViewAssetLoader
import com.google.common.util.concurrent.MoreExecutors
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * The phone UI is a local web page (assets/ui) talking to native code through
 * `window.Native`. Audio plays in [PlaybackService] so it keeps going with the screen
 * off and shows up in Android Auto.
 *
 * Other apps can set the position with a link:
 *   booksync://position?book=<id>&time=<seconds>   (or &word=<n> / &percent=<0-100>)
 */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var root: FrameLayout

    // 0: the app is kept clear of the system bars and the keyboard. 1 and 2: the reader has the
    // whole screen and is told how much room the bars take (2 also hides them).
    @Volatile private var readerMode = 0
    // The reader has a page on screen and wants the volume buttons to turn it.
    @Volatile private var pageKeys = false
    // Why the last attempt to play failed ("" when it is fine). Shown by the page.
    @Volatile private var playError = ""
    // Player commands that arrived before the connection to the playback service was ready.
    private val waiting = ArrayList<() -> Unit>()
    @Volatile private var lastInsets: WindowInsetsCompat? = null
    private lateinit var downloader: Downloader
    private var controller: MediaController? = null
    private val main = Handler(Looper.getMainLooper())
    private val background = Executors.newSingleThreadExecutor()

    // Player state, refreshed on the main thread, read by JS from the bridge thread.
    @Volatile private var state = JSONObject()
    @Volatile private var pendingLink: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        downloader = Downloader(this) { ev, data -> sendToJs(ev, data) }
        downloader.resume()
        Updater.tell = { ev, data -> sendToJs(ev, data) }
        background.execute { Updater.tidy(this) }
        pendingLink = linkFrom(intent)

        root = FrameLayout(this)
        web = WebView(this)
        root.addView(web)
        setContentView(root)
        // Draw behind the system bars on every Android version (15 does anyway). The page is kept
        // clear of them with padding, except in the reader: see applyInsets.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION") run {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        root.setBackgroundColor(Color.parseColor("#FBFAF7"))
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            lastInsets = insets
            applyInsets()
            insets
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/books/", WebViewAssetLoader.InternalStoragePathHandler(this, BookStore.root(this)))
            .build()
        // debug builds can be inspected from a PC over USB (chrome://inspect), which is how the page is tested on a device
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.setBackgroundColor(Color.parseColor("#FBFAF7"))
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val resp = loader.shouldInterceptRequest(request.url) ?: return null
                // sync data changes when you refresh a book: never let the WebView cache it
                resp.responseHeaders = (resp.responseHeaders ?: emptyMap()) + mapOf("Cache-Control" to "no-cache")
                return resp
            }
        }
        web.addJavascriptInterface(Bridge(), "Native")
        web.loadUrl("https://appassets.androidplatform.net/assets/ui/index.html")

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    @Suppress("DEPRECATION")
    private fun screen(): android.view.Display? =
        if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay

    /**
     * Ask for the screen's highest refresh rate (90/120/144 Hz where it has one) while something
     * on it is moving. Left alone, Android draws this app at 60 frames a second on such screens,
     * and a sliding page then looks jittery next to everything else on the phone.
     *
     * Only while it moves: held all the time, the request also keeps the screen from slowing
     * down while a page of text just sits there being read, which is most of the time, and a
     * screen redrawing a still page 120 times a second is the app's largest waste of battery.
     * The page says when it starts and stops moving (fastScreen).
     */
    @Volatile private var fast = false
    private fun preferFastScreen(on: Boolean) {
        try {
            val d = screen() ?: return
            val now = d.mode
            val best = d.supportedModes
                .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
                .maxByOrNull { it.refreshRate } ?: return
            val a = window.attributes
            val wantMode = if (on) best.modeId else 0
            val wantRate = if (on) best.refreshRate else 0f
            if (a.preferredDisplayModeId != wantMode || a.preferredRefreshRate != wantRate) {
                window.attributes = a.apply { preferredDisplayModeId = wantMode; preferredRefreshRate = wantRate }
            }
            if (Build.VERSION.SDK_INT >= 35) {
                // Android 15 picks a rate per view, and would otherwise settle on 60 for a web page
                window.isFrameRatePowerSavingsBalanced = !on
                web.requestedFrameRate = if (on) android.view.View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
                                         else android.view.View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
            }
        } catch (e: Exception) { /* a screen that won't say: stay at its default */ }
    }

    private val barTypes = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()

    /** Room the bars and the keyboard take, in CSS px, for the reader to lay itself out around. */
    private fun insetsFor(mode: Int): JSONObject {
        val o = JSONObject().put("top", 0).put("bottom", 0).put("kb", 0)
        val insets = lastInsets ?: return o
        if (mode == 0) return o
        val d = resources.displayMetrics.density.toDouble()
        // "ignoring visibility": the same numbers whether the bars are showing or hidden, so the
        // page doesn't move when the controls come and go
        val stable = insets.getInsetsIgnoringVisibility(barTypes)
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        return o.put("top", Math.round(stable.top / d)).put("bottom", Math.round(stable.bottom / d))
            .put("kb", Math.round(ime.bottom / d))
    }

    private fun applyInsets() {
        val insets = lastInsets ?: return
        if (readerMode == 0) {
            val bars = insets.getInsets(barTypes)
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            root.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
        } else {
            val stable = insets.getInsetsIgnoringVisibility(barTypes)
            root.setPadding(stable.left, 0, stable.right, 0)
        }
        sendToJs("insets", insetsFor(readerMode))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val link = linkFrom(intent)
        if (link.isNotEmpty()) sendToJs("link", JSONObject(link))
    }

    /** booksync://position?book=…&time=… -> JSON for the page, "" for anything else. */
    private fun linkFrom(intent: Intent?): String {
        val uri = intent?.data ?: return ""
        if (uri.scheme != "booksync") return ""
        val o = JSONObject()
        for (k in listOf("book", "time", "word", "percent", "play")) uri.getQueryParameter(k)?.let { o.put(k, it) }
        return o.toString()
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        future.addListener({
            try {
                controller = future.get().also { c ->
                    c.addListener(object : Player.Listener {
                        // something about the player changed: tell the page now, so it need not keep asking
                        override fun onEvents(player: Player, events: Player.Events) { ticker.run(); sendToJs("player", JSONObject()) }
                        override fun onPlayerError(error: PlaybackException) {
                            val cause = generateSequence(error as Throwable) { it.cause }.last()
                            playError = "${error.errorCodeName}: ${cause.message ?: error.message ?: "unknown"}"
                            refreshState()
                            sendToJs("toast", JSONObject().put("text", "The audio can't be played. $playError"))
                        }
                        override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) playError = "" }
                    })
                }
                playError = ""
            } catch (e: Exception) {
                playError = "could not connect to the player (${e.cause?.message ?: e.message})"
            }
            ticker.run()
            sendToJs("player", JSONObject())
            val todo = ArrayList(waiting)
            waiting.clear()
            if (controller != null) todo.forEach { it() }
        }, MoreExecutors.directExecutor())
        main.post(ticker)
        downloader.visible = true
        Updater.onScreen = true
    }

    override fun onResume() {
        super.onResume()
        preferFastScreen(fast)
        sendToJs("resume", JSONObject()) // e.g. back from the "All files access" settings screen
        matchFiles(force = false)
    }

    /**
     * Background pass: scan the phone, give each book the files that match it, add new ebooks
     * if that is switched on, then send books that have both halves to the PC for syncing.
     */
    private fun matchFiles(force: Boolean) = background.execute {
        val ready = LibrarySync.run(this, force) { ev, data -> sendToJs(ev, data) }
        if (prefs.getBoolean("auto_sync", true)) downloader.autoSync(ready)
        downloader.autoFetch() // books the server found by itself (it checks the setting and the connection)
    }

    override fun onStop() {
        downloader.visible = false
        Updater.onScreen = false
        // A newer app fetched from the PC goes in now: nobody is looking, and nothing is playing.
        // (Installing ends the app; the next start is the new version.)
        if (Updater.quiet(this) && !PlaybackService.busy()) {
            val app = applicationContext
            Thread { Updater.install(app, byUser = false) }.start()
        }
        main.removeCallbacks(ticker)
        controller?.release()
        controller = null
        super.onStop()
    }

    @Deprecated("Back is handled by the page first (sheets -> reader -> library)")
    override fun onBackPressed() {
        web.evaluateJavascript("window.handleBack ? handleBack() : false") { handled ->
            if (handled != "true") @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    /** Keeps the player's state fresh for the page: once a second while it plays (the page works
     * out the moments in between), and otherwise only when the player reports a change. */
    private val ticker = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            refreshState()
            if (controller?.isPlaying == true) main.postDelayed(this, 1000)
        }
    }

    private fun loadedBook(c: MediaController): String? = c.currentMediaItem?.mediaId?.substringBefore('/')

    /** Volume down/up turn the page while the reader asks for it and nothing is playing. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (pageKeys && (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) &&
            controller?.playWhenReady != true) {
            // held down, it keeps turning: one page about every third of a second
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount % 6 == 0) {
                sendToJs("pagekey", JSONObject().put("dir", if (code == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1))
            }
            return true // also swallows the key-up, so the volume panel never shows
        }
        return super.dispatchKeyEvent(event)
    }

    private fun refreshState() {
        val c = controller ?: run {
            state = JSONObject().put("connected", false).put("book", JSONObject.NULL).put("playing", false)
                .put("wants", false).put("time", 0.0).put("speed", 1.0).put("at", System.currentTimeMillis())
                .put("error", playError)
            return
        }
        val bookId = loadedBook(c)
        var time = 0.0
        var segment = -1
        if (bookId != null) {
            val segs = Timeline.get(this, bookId)
            segs.getOrNull(c.currentMediaItemIndex)?.let {
                time = it.globalStart + c.currentPosition / 1000.0
                segment = c.currentMediaItemIndex
            }
        }
        state = JSONObject()
            .put("book", bookId ?: JSONObject.NULL)
            .put("playing", c.isPlaying)
            .put("wants", c.playWhenReady)
            .put("time", time)
            .put("segment", segment)
            .put("speed", c.playbackParameters.speed.toDouble())
            .put("at", System.currentTimeMillis())
            // for the page to explain a Play that produced no sound
            .put("connected", true).put("pstate", c.playbackState).put("items", c.mediaItemCount).put("error", playError)
            // the book was asked for but its chapters aren't in the player yet: "time" means nothing
            .put("loading", bookId != null && c.currentMediaItem?.mediaId?.contains('/') != true)
            .put("car", PlaybackService.inCar)
            .put("sleep", PlaybackService.sleepLeft())
    }

    private fun sendToJs(event: String, data: JSONObject) = main.post {
        web.evaluateJavascript("window.onNative && onNative(${JSONObject.quote(event)}, $data)", null)
    }

    /**
     * Make sure the player holds this book, then run [then] on the main thread.
     * A book that isn't loaded yet starts at [startAt] (seconds into the book) when given,
     * otherwise where it was left.
     */
    private fun withBook(bookId: String, startAt: Double? = null, then: (MediaController, Boolean) -> Unit): Boolean = main.post {
        val c = controller ?: run {
            // not connected to the playback service yet: do it as soon as we are
            if (waiting.size < 20) waiting.add { withBook(bookId, startAt, then) }
            return@post
        }
        val loaded = loadedBook(c) == bookId
        if (!loaded) {
            if (startAt != null) BookStore.savePosition(this, bookId, -1, startAt, "audio")
            c.setMediaItem(MediaItem.Builder().setMediaId(bookId).build())
            c.prepare()
        }
        then(c, loaded)
        refreshState()
    }

    private fun seekGlobal(c: MediaController, bookId: String, t: Double, tries: Int = 15) {
        val segs = Timeline.get(this, bookId)
        if (segs.isEmpty()) return
        // Just after a book is loaded the player still holds one stand-in item; its chapters
        // arrive a moment later. A seek before then would land in the wrong place, so wait.
        val expanded = c.mediaItemCount >= segs.size && c.currentMediaItem?.mediaId?.contains('/') == true
        if (!expanded) {
            if (tries > 0) main.postDelayed({
                controller?.let { if (loadedBook(it) == bookId) seekGlobal(it, bookId, t, tries - 1) }
            }, 100)
            return
        }
        val idx = Timeline.indexAt(segs, t)
        val ms = ((t - segs[idx].globalStart) * 1000).toLong().coerceAtLeast(0)
        if (idx < c.mediaItemCount) c.seekTo(idx, ms)
    }

    private val network = Executors.newFixedThreadPool(2)
    private val prefs by lazy { getSharedPreferences("booksync", MODE_PRIVATE) }

    private fun lookupError(e: Exception): String = when (e) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException ->
            "No internet connection for the lookup."
        else -> e.message ?: e.toString()
    }

    /** Cover art from Open Library for a book that has none (only when online lookup is on). */
    private fun fetchCoverIfMissing(id: String) {
        if (!prefs.getBoolean("lookup", true)) return
        val m = BookStore.meta(this, id) ?: return
        if (BookStore.cover(this, id, m) != null || m.optString("title").let { it.isEmpty() || it == "Untitled" }) return
        val url = Lookup.findCover(m.optString("title"), m.optString("author")) ?: return
        if (Lookup.download(url, File(BookStore.dir(this, id), "cover.jpg"))) {
            LibrarySync.thumbnail(this, id)
            sendToJs("library", JSONObject())
        }
    }

    inner class Bridge {
        private val ctx get() = this@MainActivity

        // -------- library
        @JavascriptInterface fun library(): String = BookStore.list(ctx).toString()
        @JavascriptInterface fun meta(id: String): String = BookStore.meta(ctx, id)?.toString() ?: "null"
        @JavascriptInterface fun position(id: String): String = BookStore.position(ctx, id).toString()
        @JavascriptInterface fun savePosition(id: String, word: Int, time: Double, source: String) =
            BookStore.savePosition(ctx, id, word, time, source)
        @JavascriptInterface fun highlights(id: String): String = BookStore.highlights(ctx, id)
        @JavascriptInterface fun saveHighlights(id: String, json: String) =
            try { BookStore.saveHighlights(ctx, id, json) } catch (e: Exception) { }
        @JavascriptInterface fun pendingLink(): String = pendingLink.also { pendingLink = "" }
        /** Places kept for this book (see BookStore.addPlace), oldest first. */
        @JavascriptInterface fun places(id: String): String = try { BookStore.places(ctx, id) } catch (e: Exception) { "[]" }
        @JavascriptInterface fun addPlace(id: String, word: Int, time: Double, kind: String) =
            try { BookStore.addPlace(ctx, id, word, time, kind) } catch (e: Exception) { }
        @JavascriptInterface fun removePlace(id: String, at: Double) =
            try { BookStore.removePlace(ctx, id, at) } catch (e: Exception) { }

        // -------- PC
        @JavascriptInterface fun server(): String =
            JSONObject().put("url", downloader.server).put("code", downloader.code).toString()
        @JavascriptInterface fun setServer(url: String, code: String) { downloader.server = url; downloader.code = code }
        @JavascriptInterface fun listRemote() = downloader.listRemote()
        @JavascriptInterface fun download(id: String) = downloader.download(id, audio = true)
        @JavascriptInterface fun refreshSync(id: String) = downloader.download(id, audio = false)
        @JavascriptInterface fun deleteBook(id: String) = main.post {
            controller?.let { c -> if (loadedBook(c) == id) { c.stop(); c.clearMediaItems() } }
            LibrarySync.ignore(ctx, BookStore.meta(ctx, id)?.optString("src_epub").orEmpty()) // don't auto-add it again
            BookStore.delete(ctx, id)
            Timeline.invalidate(id)
            sendToJs("library", JSONObject())
        }

        // -------- books already on this phone
        @JavascriptInterface fun hasFileAccess(): Boolean = PhoneScan.hasAccess(ctx)
        @JavascriptInterface fun requestFileAccess() = main.post { PhoneScan.requestAccess(ctx) }
        /** {epubs, folders} for choosing a book's files by hand. */
        @JavascriptInterface fun scanPhone() = background.execute {
            val result = try { PhoneScan.toJson(PhoneScan.scan()) } catch (e: Exception) { JSONObject().put("error", e.message ?: "Scan failed") }
            sendToJs("scan", result)
        }
        /** Scan now and match files to books (also runs by itself when the app is opened). */
        @JavascriptInterface fun matchNow() { matchFiles(force = true) }
        /** {epubs, audio}: files found on the phone that belong to no book in the library. */
        @JavascriptInterface fun looseFiles(): String = LibrarySync.loose.toString()
        @JavascriptInterface fun autoEpubs(): Boolean = LibrarySync.autoEpubs(ctx)
        @JavascriptInterface fun setAutoEpubs(on: Boolean) { prefs.edit().putBoolean("auto_epubs", on).apply(); if (on) matchFiles(force = true) }
        /**
         * The page's own settings (theme, text size, sort order). Kept here as well as in the
         * WebView's storage, which is written late and loses a change if the app is closed soon after.
         */
        @JavascriptInterface fun uiPrefs(): String = prefs.getString("ui_prefs", "") ?: ""
        @JavascriptInterface fun setUiPrefs(json: String) { prefs.edit().putString("ui_prefs", json).commit() }
        @JavascriptInterface fun autoFetch(): Boolean = prefs.getBoolean("auto_fetch", true)
        @JavascriptInterface fun setAutoFetch(on: Boolean) { prefs.edit().putBoolean("auto_fetch", on).apply(); if (on) downloader.autoFetch() }
        @JavascriptInterface fun autoSync(): Boolean = prefs.getBoolean("auto_sync", true)
        @JavascriptInterface fun setAutoSync(on: Boolean) { prefs.edit().putBoolean("auto_sync", on).apply(); if (on) matchFiles(force = true) }

        /**
         * Give a book its files from this phone. [targetId] "" makes a new book. An ebook is
         * turned into reader pages here on the phone; audio plays from where it is. A book with
         * both is then sent to the PC to be synced.
         */
        @JavascriptInterface fun addFromPhone(targetId: String, epubPath: String, folderPath: String, title: String) =
            background.execute {
                try {
                    val id = targetId.ifEmpty {
                        BookStore.createLocal(ctx, JSONObject().put("title", Matcher.cleanTitle(title).ifEmpty { "Untitled" }))
                    }
                    if (folderPath.isNotEmpty()) AudioTags.attachAudio(ctx, id, PhoneScan.audioFilesFor(folderPath))
                    sendToJs("library", JSONObject().put("added", id))
                    if (epubPath.isNotEmpty() && !LibrarySync.attachEpub(ctx, id, File(epubPath))) {
                        sendToJs("toast", JSONObject().put("text", "That ebook couldn't be read. It may be DRM-protected or damaged."))
                    }
                    sendToJs("library", JSONObject())
                    val m = BookStore.meta(ctx, id)
                    val both = m != null && (m.optJSONArray("chapters")?.length() ?: 0) > 0 &&
                        (m.optJSONArray("tracks")?.length() ?: 0) > 0 && m.optString("src_epub").isNotEmpty()
                    if (both && (epubPath.isNotEmpty() || folderPath.isNotEmpty())) downloader.sync(id)
                    fetchCoverIfMissing(id)
                    matchFiles(force = true) // the other half may be on the phone too
                } catch (e: Exception) {
                    sendToJs("toast", JSONObject().put("text", "Couldn't add it: " + (e.message ?: e.toString())))
                }
            }
        /** Send this book's ebook and audio to the PC to be synced. */
        @JavascriptInterface fun syncWithPc(id: String) = downloader.sync(id)

        // -------- the app itself, kept up to date from the PC (see Updater)
        @JavascriptInterface fun appVersion(): String = Updater.version(ctx)
        @JavascriptInterface fun updateInfo(): String = Updater.info(ctx)?.toString() ?: ""
        @JavascriptInterface fun installUpdate() { val app = applicationContext; Thread { Updater.install(app, byUser = true) }.start() }
        @JavascriptInterface fun autoUpdate(): Boolean = Updater.enabled(ctx)
        @JavascriptInterface fun setAutoUpdate(on: Boolean) { Updater.setEnabled(ctx, on); if (on) downloader.autoFetch() }

        // -------- online lookup, placeholders, collections
        @JavascriptInterface fun lookupEnabled(): Boolean = prefs.getBoolean("lookup", true)
        @JavascriptInterface fun setLookup(on: Boolean) = prefs.edit().putBoolean("lookup", on).apply()
        @JavascriptInterface fun lookupSearch(query: String) = network.execute {
            val out = JSONObject().put("query", query)
            try { out.put("results", Lookup.search(query)) } catch (e: Exception) { out.put("error", lookupError(e)) }
            sendToJs("lookup", out)
        }
        /** A book you don't have yet: {title, author, year?, cover_url?, collection?, series_pos?}. Returns its id. */
        @JavascriptInterface fun addPlaceholder(json: String): String {
            val o = JSONObject(json)
            val coverUrl = o.optString("cover_url")
            o.remove("cover_url"); o.remove("thumb_url")
            o.put("wanted", true) // a book you asked for: the shelf says what it still lacks
            val id = BookStore.createLocal(ctx, o)
            network.execute {
                if (coverUrl.isNotEmpty()) Lookup.download(coverUrl, File(BookStore.dir(ctx, id), "cover.jpg"))
                else fetchCoverIfMissing(id)
                LibrarySync.thumbnail(ctx, id)
                sendToJs("library", JSONObject())
                matchFiles(force = true)
            }
            return id
        }
        @JavascriptInterface fun editBook(id: String, json: String) {
            BookStore.update(ctx, id, JSONObject(json))
            Timeline.invalidate(id)
        }
        @JavascriptInterface fun lookupSeries(id: String) = network.execute {
            val out = JSONObject().put("id", id)
            try {
                val m = BookStore.meta(ctx, id) ?: throw IllegalStateException("Book not found")
                out.put("series", Lookup.series(m.optString("title"), m.optString("author")))
            } catch (e: Exception) { out.put("error", lookupError(e)) }
            sendToJs("series", out)
        }
        /**
         * {name, books:[{title, author, pos, year}]}: books you already have join the collection;
         * the others are added as placeholders, with cover art looked up.
         */
        @JavascriptInterface fun createCollection(json: String) = network.execute {
            try {
                val o = JSONObject(json)
                val name = o.getString("name")
                val books = o.getJSONArray("books")
                val mine = BookStore.list(ctx)
                val byTitle = (0 until mine.length()).map { mine.getJSONObject(it) }
                    .associateBy { BookStore.titleKey(it.optString("title")) }
                var added = 0
                for (i in 0 until books.length()) {
                    val b = books.getJSONObject(i)
                    val have = byTitle[BookStore.titleKey(b.optString("title"))]
                    val fields = JSONObject().put("collection", name).put("series_pos", b.optDouble("pos", (i + 1).toDouble()))
                    val id = if (have != null) have.getString("id").also { BookStore.update(ctx, it, fields) }
                    else {
                        added++
                        BookStore.createLocal(ctx, fields.put("wanted", true).put("title", b.optString("title")).put("author", b.optString("author"))
                            .apply { if (!b.isNull("year")) put("year", b.optInt("year")) })
                    }
                    sendToJs("library", JSONObject())
                    fetchCoverIfMissing(id)
                }
                sendToJs("library", JSONObject())
                sendToJs("toast", JSONObject().put("text", "\"$name\" created: $added book(s) added as missing."))
                matchFiles(force = true)
            } catch (e: Exception) {
                sendToJs("toast", JSONObject().put("text", "Couldn't create the collection: " + (e.message ?: e.toString())))
            }
        }

        // -------- player
        @JavascriptInterface fun state(): String = state.toString()
        @JavascriptInterface fun open(id: String) = withBook(id) { _, _ -> }
        @JavascriptInterface fun play(id: String) = withBook(id) { c, _ -> c.play() }
        @JavascriptInterface fun pause() = main.post { controller?.pause() }
        /** False, and nothing happens, when the audio file holding second [t] isn't on this phone. */
        @JavascriptInterface fun seek(id: String, t: Double): Boolean {
            val segs = Timeline.get(ctx, id)
            if (segs.isNotEmpty() && segs.none { t >= it.globalStart - 0.001 && t < it.globalEnd + 0.5 }) return false
            withBook(id, startAt = t) { c, loaded -> if (loaded) seekGlobal(c, id, t) }
            return true
        }
        /** The sync data or audio for this book changed: rebuild its chapter list in the player. */
        @JavascriptInterface fun reload(id: String) = main.post {
            val c = controller ?: return@post
            refreshState() // position under the old chapter list, before it is rebuilt
            Timeline.invalidate(id)
            if (loadedBook(c) != id) return@post
            val wasPlaying = c.playWhenReady
            if (wasPlaying) state.optDouble("time").let { BookStore.savePosition(ctx, id, -1, it, "audio") }
            c.setMediaItem(MediaItem.Builder().setMediaId(id).build())
            c.prepare()
            if (wasPlaying) c.play()
        }
        @JavascriptInterface fun setSpeed(r: Double) = main.post { controller?.setPlaybackSpeed(r.toFloat()) }
        /** Sleep timer: pause the narrator after this many minutes of listening (0 = off). */
        @JavascriptInterface fun setSleep(minutes: Double) = main.post {
            if (!PlaybackService.setSleep(minutes)) sendToJs("toast", JSONObject().put("text", "The player isn't ready yet. Try again in a moment."))
            ticker.run()
            sendToJs("player", JSONObject())
        }

        // -------- screen
        /** The volume buttons turn pages (true) or do their usual job (false). */
        @JavascriptInterface fun pageKeys(on: Boolean) { pageKeys = on }
        /**
         * 0: the rest of the app. 1: the reader with its controls, system bars showing over it.
         * 2: the reader full screen, system bars hidden (a swipe from the edge shows them briefly).
         * Returns the room the bars take in that mode, so the page can be laid out straight away.
         */
        @JavascriptInterface fun immersive(mode: Int): String {
            readerMode = mode
            main.post {
                val c = WindowInsetsControllerCompat(window, root)
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (mode == 2) c.hide(WindowInsetsCompat.Type.systemBars()) else c.show(WindowInsetsCompat.Type.systemBars())
                applyInsets()
            }
            return insetsFor(mode).toString()
        }
        /** The page's theme: the area behind the system bars takes its colour, their icons its contrast. */
        @JavascriptInterface fun setTheme(bg: String, dark: Boolean) = main.post {
            try { root.setBackgroundColor(Color.parseColor(bg)) } catch (e: IllegalArgumentException) { }
            WindowInsetsControllerCompat(window, root).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        /** For the troubleshooting readout: the screen's rate now and the highest it offers. */
        @JavascriptInterface fun screenRates(): String = try {
            val d = screen()
            val now = d?.refreshRate ?: 0f
            val max = d?.supportedModes?.maxOfOrNull { it.refreshRate } ?: now
            "${Math.round(now)}/${Math.round(max)} Hz"
        } catch (e: Exception) { "" }
        /** Battery level 0-100 for the line under the page (-1 if unknown). */
        @JavascriptInterface fun battery(): Int = try {
            (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (e: Exception) { -1 }
        /** The page starts (true) or has stopped (false) moving: see preferFastScreen. */
        @JavascriptInterface fun fastScreen(on: Boolean) = main.post { fast = on; preferFastScreen(on) }
        @JavascriptInterface fun keepScreenOn(on: Boolean) = main.post {
            if (on) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        @JavascriptInterface fun storageUsed(): Long =
            BookStore.root(ctx).walkBottomUp().filter(File::isFile).sumOf(File::length)
    }
}
