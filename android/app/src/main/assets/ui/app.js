"use strict";
/* BookSync for Android: library, books from the PC or this phone, synced reader + player.
 * Audio plays natively (PlaybackService) via window.Native, so it keeps going with the
 * screen off and in Android Auto. Sync maths:
 *   alignment.times[i] = second (from the start of the book) at which word i is spoken.
 */
const $ = (s) => document.querySelector(s);
const scroller = $("#scroller");
const track = $("#track"), strip = $("#strip"), snapsEl = $("#snaps");
/* Three panes: one holds the chapter being read, the other two the chapters before and after.
 * Which pane plays which part changes as you read on (see crossInto). */
const PANES = ["a", "b", "c"].map((k) => {
  const pane = $("#pane-" + k);
  return { pane, el: pane.firstElementChild, ch: -1, book: "", pages: 0, placed: false };
});
let CUR = PANES[0], PREV = PANES[1], NEXT = PANES[2];
let textEl = CUR.el; // the chapter being read
const TAP_MS = 260; // how long after a tap a second one still makes it a double tap
const measEl = $("#measure");
const WPP = 250; // words per page for the library's rough "about N pages" (the reader counts real pages)

const S = {
  book: null, times: null, tArr: null, first: -1, last: -1,
  ch: -1, chStart: 0, spans: [], nowWord: -1,
  page: 0, pages: 1, anchor: 0, chrome: false, // page within the chapter, pages in it, the word the page was opened at
  following: true, textMoved: false,
  scrubbing: false, chScrubbing: false, lastSave: 0, saveTimer: null,
  downloads: {}, lib: [], noText: false, attachTo: null, audioChapters: [], highlights: [], found: null,
  searchRun: 0, wordsCache: {}, scan: null, pick: { epub: null, folder: null },
};

// ------------------------------------------------------------------ helpers
function fmt(sec) {
  sec = Math.max(0, Math.floor(sec || 0));
  const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = sec % 60;
  return (h ? h + ":" + String(m).padStart(2, "0") : m) + ":" + String(s).padStart(2, "0");
}
function parseTime(str) {
  const parts = String(str).trim().split(":").map(Number);
  if (!parts.length || parts.some((n) => !isFinite(n))) return null;
  return parts.reduce((acc, n) => acc * 60 + n, 0);
}
function esc(s) { return String(s ?? "").replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c])); }
function mb(bytes) { return bytes > 1e9 ? (bytes / 1e9).toFixed(1) + " GB" : Math.max(1, Math.round(bytes / 1e6)) + " MB"; }
const VIEWS = ["library", "add", "remote", "local", "reader"];
const SHEETS = ["goto", "search", "contents", "now", "series", "details"];
function show(view) { for (const v of VIEWS) $("#" + v).classList.toggle("hidden", v !== view); }
function visible(id) { return !$("#" + id).classList.contains("hidden"); }
function openSheet(id) { $("#" + id).classList.remove("hidden"); syncPageKeys(); }
function closeSheets() { for (const s of SHEETS) $("#" + s).classList.add("hidden"); relayoutSoon(); syncPageKeys(); }
let toastTimer;
function toast(msg, ms = 3500) {
  const t = $("#toast"); t.textContent = msg; t.classList.remove("hidden");
  clearTimeout(toastTimer); toastTimer = setTimeout(() => t.classList.add("hidden"), ms);
}

/* ---- the screen, which is where the battery goes ----
 * Its fastest refresh rate is asked for only while something on it moves, and handed back when
 * the page is still again (see preferFastScreen in MainActivity). And it is held on, past
 * Android's own timeout, only while that helps someone: see syncScreenOn. */
let lastTouchedAt = Date.now(), fastOn = false, fastTimer = 0, screenHeld = null;
function fastScreen() {
  if (!fastOn) { fastOn = true; try { Native.fastScreen(true); } catch (e) {} }
  clearTimeout(fastTimer);
  fastTimer = setTimeout(() => { fastOn = false; try { Native.fastScreen(false); } catch (e) {} }, 2500);
}
const SCREEN_HELD_MS = 15 * 60000, READING_HELD_MS = 5 * 60000;
/** Hold the screen on while books are being fetched or sent, and while the narrator plays with the
 * book on screen. But not in the car (nobody is reading along there), and, unless the reader asks
 * for it, not for longer than a quarter of an hour without a touch: a phone put down with the
 * narrator running would otherwise light its screen for the rest of the book.
 * A page being read in silence is held for five minutes after the last touch (or page turn by
 * volume button): a slow page must not dim half way down, and a phone put down still sleeps soon. */
function syncScreenOn() {
  const open = !!S.book && visible("reader"), idle = Date.now() - lastTouchedAt;
  const along = open && P.playing() && !P.s.car && (prefs.keepOn || idle < SCREEN_HELD_MS);
  const reading = open && !S.noText && idle < READING_HELD_MS;
  const on = busy() || along || reading;
  if (on === screenHeld) return;
  screenHeld = on;
  try { Native.keepScreenOn(on); } catch (e) {}
}
document.addEventListener("touchstart", () => { lastTouchedAt = Date.now(); fastScreen(); if (screenHeld === false) syncScreenOn(); }, { passive: true, capture: true });
document.addEventListener("scroll", fastScreen, { passive: true, capture: true });
function pageCount() { return PG.total; }

// ------------------------------------------------------------------ native bridge
const P = {
  s: { book: null, playing: false, wants: false, time: 0, speed: 1, at: Date.now() },
  poll() {
    let s;
    try { s = JSON.parse(Native.state()); } catch (e) { return; }
    // Just after a skip the player may still report where it was. Until it catches up (or 4 s
    // pass) keep the place that was asked for, so a second quick skip adds to the first and the
    // page never follows the narrator back to where it used to be.
    const k = this.sought;
    if (k) {
      if (Date.now() - k.at > 4000 || s.book !== k.book || (!s.loading && Math.abs(s.time - k.t) < 4)) this.sought = null;
      else Object.assign(s, { time: k.t, at: Date.now(), playing: false });
    }
    // The book is still being loaded into the player: its position means nothing yet.
    if (s.loading && S.book && s.book === S.book.id && !this.sought) {
      Object.assign(s, { time: this.s.book === s.book ? this.s.time : S.localTime || 0, at: Date.now(), playing: false });
    }
    this.s = s;
  },
  mine() { return S.book && this.s.book === S.book.id; },
  playing() { return this.mine() && this.s.wants; },
  time() {
    const s = this.s;
    if (!this.mine()) return S.localTime || 0;
    return s.playing ? s.time + ((Date.now() - s.at) / 1000) * s.speed : s.time;
  },
  /** Move the narrator. False (and nothing happens) if that part's audio file isn't on the phone. */
  seek(t) {
    t = Math.max(0, Math.min(t, S.book.duration - 0.5));
    if (Native.seek(S.book.id, t) === false) {
      toast("The audio for that part of the book isn't on this phone.", 5000);
      return false;
    }
    S.localTime = t;
    this.sought = { book: S.book.id, t, at: Date.now() };
    Object.assign(this.s, { book: S.book.id, time: t, at: Date.now() });
    return true;
  },
  play() {
    if (!S.book.audio_ready) { toast("The audio for this book isn't on the phone yet."); return; }
    const t = this.time();
    Native.play(S.book.id);
    Object.assign(this.s, { book: S.book.id, wants: true, playing: true, time: t, at: Date.now() });
    clearTimeout(this.startCheck);
    this.startCheck = setTimeout(() => this.checkStarted(), 5000);
    setTimeout(tick, 30); // the highlight starts with the narrator, not a quarter second later
  },
  /** Five seconds after Play: if nothing is playing, show what the player reports. */
  checkStarted() {
    if (!S.book) return;
    this.poll();
    const s = this.s;
    if (s.playing || (!s.wants && !s.error && s.connected !== false)) return; // playing, or paused again by you
    const why = s.connected === false ? "the player service is not connected (close BookSync fully and open it again)"
      : s.error ? s.error
      : s.items === 0 ? "none of this book's audio files could be opened"
      : s.pstate === 2 ? "the audio file is still loading"
      : "the player gave no reason (state " + s.pstate + ", " + s.items + " parts)";
    toast("The audio didn't start: " + why + ".", 12000);
  },
  pause() { const t = this.time(); clearTimeout(this.startCheck); Native.pause(); Object.assign(this.s, { wants: false, playing: false, time: t }); },
};
window.onNative = (ev, data) => {
  if (ev === "download") onDownload(data);
  else if (ev === "lookup") onLookup(data);
  else if (ev === "series") onSeries(data);
  else if (ev === "toast") toast(data.text, 7000);
  else if (ev === "scanning") onScanning(data);
  else if (ev === "matched") onMatched(data);
  else if (ev === "remote") renderRemote(data);
  else if (ev === "update") onUpdate(data);
  else if (ev === "scan") renderScan(data);
  else if (ev === "library") { renderLibrary(); if (visible("add")) drawLookup(); }
  else if (ev === "player") { P.poll(); if (S.book) tick(); }
  else if (ev === "resume") { onResume(); drawUpdate(); if (S.book && visible("reader")) Native.immersive(S.chrome ? 1 : 2); }
  else if (ev === "insets") applyInsets(data);
  else if (ev === "pagekey") { lastTouchedAt = Date.now(); if (S.book && !S.noText && visible("reader") && !SHEETS.some(visible)) { if (S.chrome) setChrome(false); turnPage(data.dir); } }
  else if (ev === "link") followLink(data);
};
window.handleBack = () => {
  for (const s of SHEETS) if (visible(s)) { $("#" + s).classList.add("hidden"); relayoutSoon(); syncPageKeys(); return true; }
  if (visible("aa-menu")) { $("#aa-menu").classList.add("hidden"); return true; }
  if (visible("library")) return false;
  if (visible("reader")) closeReader();
  show("library"); renderLibrary();
  return true;
};
document.querySelectorAll(".back").forEach((b) => (b.onclick = () => window.handleBack()));
document.querySelectorAll(".close-sheet").forEach((b) => (b.onclick = closeSheets));

// ------------------------------------------------------------------ settings
/** Saved settings: the app's own copy first (it is written at once), the WebView's as a fallback. */
function savedPrefs() {
  for (const read of [() => Native.uiPrefs(), () => localStorage.getItem("booksync-prefs")]) {
    try { const p = JSON.parse(read() || ""); if (p && typeof p === "object") return p; } catch (e) {}
  }
  return {};
}
const prefs = Object.assign({ theme: "light", font: 1.15, speed: 1, tapPlay: true, volPage: true, libView: "shelf", libSort: "recent" }, savedPrefs());
/** The orders books can be shown in. "recent" is the order the library hands them over: last read or added first. */
const SORTS = { recent: "Recently read", added: "Date added", title: "Title", author: "Author", series: "Series, in order" };
if (prefs.libSort === "collections") prefs.libSort = "series"; // its name before 1.5
if (!SORTS[prefs.libSort]) prefs.libSort = "recent";
if (!SORTS[prefs.remoteSort] || prefs.remoteSort === "recent") prefs.remoteSort = "added";
function applyPrefs() {
  document.documentElement.dataset.theme = prefs.theme;
  document.documentElement.style.setProperty("--font", prefs.font + "rem");
  $("#speed").value = String(prefs.speed);
  $("#tap-play").checked = prefs.tapPlay;
  $("#vol-page").checked = prefs.volPage;
  $("#diag-on").checked = !!prefs.diag;
  $("#keep-on").checked = !!prefs.keepOn;
  $("#open-last").checked = prefs.openLast !== false;
  if (!prefs.diag) $("#diag").classList.add("hidden");
  $("#font-size").textContent = Math.round((prefs.font / 1.15) * 100) + "%";
  $("#theme").textContent = { light: "Light", sepia: "Sepia", dark: "Dark" }[prefs.theme] + " theme";
  localStorage.setItem("booksync-prefs", JSON.stringify(prefs));
  try { Native.setUiPrefs(JSON.stringify(prefs)); } catch (e) {}
  // the system bars take the theme's colour (their icons go light on a dark theme)
  try { Native.setTheme({ light: "#fbfaf7", sepia: "#f4ecd8", dark: "#141518" }[prefs.theme], prefs.theme === "dark"); } catch (e) {}
}
applyPrefs();

/** Space the system bars and the keyboard take, in CSS px. All 0 outside the reader, where the app is kept clear of them natively. */
const INSETS = { top: 0, bottom: 0, kb: 0 };
function applyInsets(d) {
  if (!d || (d.top === INSETS.top && d.bottom === INSETS.bottom && d.kb === INSETS.kb)) return;
  Object.assign(INSETS, { top: +d.top || 0, bottom: +d.bottom || 0, kb: +d.kb || 0 });
  const st = document.documentElement.style;
  st.setProperty("--sat", INSETS.top + "px"); st.setProperty("--sab", INSETS.bottom + "px"); st.setProperty("--kb", INSETS.kb + "px");
  relayoutSoon();
}
/** 0: the rest of the app. 1: reader with its controls and the system bars showing. 2: reader, full screen. */
function immersive(mode) { try { applyInsets(JSON.parse(Native.immersive(mode))); } catch (e) {} }
$("#aa").onclick = () => $("#aa-menu").classList.toggle("hidden");
$("#theme").onclick = () => { prefs.theme = { light: "sepia", sepia: "dark", dark: "light" }[prefs.theme]; applyPrefs(); };
$("#font-up").onclick = () => keepPlace(() => { prefs.font = Math.min(2.6, +(prefs.font + 0.1).toFixed(2)); applyPrefs(); });
$("#font-down").onclick = () => keepPlace(() => { prefs.font = Math.max(0.7, +(prefs.font - 0.1).toFixed(2)); applyPrefs(); });
$("#tap-play").onchange = (e) => { prefs.tapPlay = e.target.checked; applyPrefs(); };
$("#vol-page").onchange = (e) => { prefs.volPage = e.target.checked; applyPrefs(); syncPageKeys(); };
$("#diag-on").onchange = (e) => { prefs.diag = e.target.checked; applyPrefs(); };
$("#keep-on").onchange = (e) => { prefs.keepOn = e.target.checked; applyPrefs(); syncScreenOn(); };
/** Tell Android whether the volume buttons should turn pages right now: only with a page on screen and nothing over it. */
function syncPageKeys() {
  const on = prefs.volPage && !!S.book && !S.noText && visible("reader") && !SHEETS.some(visible);
  try { Native.pageKeys(on); } catch (e) {}
}
$("#speed").onchange = (e) => { prefs.speed = +e.target.value; applyPrefs(); Native.setSpeed(prefs.speed); P.s.speed = prefs.speed; };
function keepPlace(fn) { fn(); relayout(); } // the page is laid out again around the same word

// ================================================================== LIBRARY
function coverUrl(b) {
  return b.cover ? `/books/${b.id}/res/${encodeURIComponent(b.cover)}` : b.has_cover ? `/books/${b.id}/cover.jpg` : "";
}
function titleKey(t) { // "The Warrior-Prophet (Prince of Nothing, Book 2)" and "warrior prophet" are the same book
  return String(t || "").replace(/\s*[(\[][^)\]]*[)\]]\s*$/, "").toLowerCase().replace(/^(the|a|an)\s+/, "").replace(/[^a-z0-9]+/g, "");
}
/**
 * "Brandon Sanderson" and "Sanderson, Brandon" are one author, filed under S. Of several authors
 * ("Matt Dinniman, Jeff Hays", "A & B") the first counts.
 */
function authorKey(a) {
  a = String(a || "").split(/\s*(?:&|;|\band\b)\s*/i)[0].trim();
  if (!a || /^[\[(]?(unknown|unknown author|no author|none|n\/a)[\])]?$/i.test(a)) return "";
  const clean = (s) => s.toLowerCase().normalize("NFKD").replace(/[^a-z0-9 ]+/g, "").replace(/\s+/g, " ").trim();
  const [first, ...rest] = a.split(/\s*,\s*/);
  if (rest.length && !/\s/.test(first)) return clean(first + " " + rest.join(" ")); // "Sanderson, Brandon"
  const parts = first.replace(/\s+(jr|sr|ii|iii|iv)\.?$/i, "").split(/\s+/);       // else a list: its first name
  return clean(parts.pop() + " " + parts.join(" "));
}
/**
 * Books in the chosen order, as groups to draw one after another: [{key, name, books}].
 * A group with no name gets no heading. On the phone a book's series is its collection; a
 * book in the PC's list carries the series it names for itself.
 */
function arrangeBooks(list, how, onPc) {
  const series = (b) => String((onPc ? b.series : b.collection) || "").trim();
  const number = (b) => { const n = onPc ? b.series_index : b.series_pos; return n == null || n === "" || !isFinite(+n) ? 1e9 : +n; };
  const added = (b) => b.added_at || b.created_at || 0;
  const byTitle = (a, b) => titleKey(a.title).localeCompare(titleKey(b.title)) || String(a.title).localeCompare(String(b.title));
  const inOrder = (a, b) => number(a) - number(b) || byTitle(a, b);
  if (how === "title") return [{ key: "", name: "", books: list.slice().sort(byTitle) }];
  if (how === "added") return [{ key: "", name: "", books: list.slice().sort((a, b) => added(b) - added(a) || byTitle(a, b)) }];
  if (how !== "author" && how !== "series") return [{ key: "", name: "", books: list.slice() }];
  const groups = new Map();
  for (const b of list) {
    const name = how === "author" ? String(b.author || "").trim() : series(b);
    const key = how === "author" ? authorKey(name) : name.toLowerCase();
    (groups.get(key) || groups.set(key, { key, name, books: [] }).get(key)).books.push(b);
  }
  const filed = (k) => k.replace(/^(the|a|an)\s+/, ""); // "The Stormlight Archive" goes under S
  const out = [...groups.values()].sort((a, b) => !a.key - !b.key || filed(a.key).localeCompare(filed(b.key))); // the unnamed group last
  for (const g of out) {
    // an author's series come first, each in order, then the books that stand alone
    g.books.sort(how === "series" ? (g.key ? inOrder : byTitle)
      : (a, b) => !series(a) - !series(b) || filed(series(a).toLowerCase()).localeCompare(filed(series(b).toLowerCase())) || inOrder(a, b));
    if (!g.key) g.name = out.length === 1 ? "" : how === "author" ? "Author not known" : "Not in a series";
  }
  return out;
}
const countOf = (n) => (n === 1 ? "1 book" : n + " books");
function sortChoices(sel, value, without) {
  sel.innerHTML = Object.entries(SORTS).filter(([k]) => k !== without).map(([k, v]) => `<option value="${k}">${v}</option>`).join("");
  sel.value = value;
}

/** What a book still needs: "" when it has everything it can have. */
function missingLabel(b) {
  if (!b.has_text && !b.track_count) return "Missing audio and text";
  if (!b.has_text) return "Missing text";
  if (!b.track_count) return "Missing audio";
  if (!b.has_audio) return `Missing ${b.track_count - b.audio_ready} of ${b.track_count} audio files`;
  return "";
}
function syncLabel(b) {
  if (!b.has_text || !b.has_audio) return "";
  if (b.has_sync && b.status === "ready") return "";
  return b.has_sync ? "Partly synced" : "Not synced yet";
}
/** Books asked for with "Download all": they report together, once the last one is in. */
const bulk = { ids: new Set(), ok: 0, failed: [] };
function busy() { return bulk.ids.size > 0 || Object.values(S.downloads).some((d) => d.uploading); }

function bookCard(b) {
  const dl = S.downloads[b.id];
  const pos = b.position || {};
  const pct = b.duration ? Math.min(100, Math.round(((pos.time || 0) / b.duration) * 100)) : 0;
  const by = [b.author, b.narrator ? "read by " + b.narrator : ""].filter(Boolean).join(" · ");
  const facts = [b.track_count ? fmt(b.duration) + " audio" : "", b.has_text ? Math.max(1, Math.ceil(b.word_count / WPP)) + " pages" : "",
    b.track_count && pct ? pct + "% listened" : "", !b.has_text && !b.track_count && b.year ? "First published " + b.year : ""].filter(Boolean).join(" · ");
  const miss = missingLabel(b), sync = syncLabel(b);
  const usable = b.has_text || b.audio_ready > 0;
  const cover = coverUrl(b);
  return `<div class="book ${usable ? "" : "ghost"}" data-id="${b.id}">
    <div class="thumb" ${cover ? `style="background-image:url('${cover}')"` : ""}></div>
    <div class="body">
      <h3>${b.series_pos != null && b.collection ? `<span class="pos">${+b.series_pos}</span> ` : ""}${esc(b.title)}</h3>
      ${by ? `<div class="by">${esc(by)}</div>` : ""}
      ${facts ? `<div class="facts">${facts}</div>` : ""}
      <div class="badges">${miss ? `<span class="badge miss">${miss}</span>` : ""}${sync ? `<span class="badge">${sync}</span>` : ""}</div>
      ${dl ? `<div class="bar"><i style="width:${Math.round((dl.progress || 0) * 100)}%"></i></div><div class="msg">${esc(dl.stage || "")}${dl.progress != null ? ` ${Math.round(dl.progress * 100)}%` : ""}</div>` : ""}
      <div class="actions">
        ${usable ? '<button class="primary open">Open</button>' : '<button class="primary addfiles">Add files</button>'}
        <button class="more">Details</button>
      </div>
    </div></div>`;
}

function thumbUrl(b) { return b.has_thumb ? `/books/${b.id}/thumb.jpg` : coverUrl(b); }
/** One short phrase for the shelf: "" when the book is complete. */
function stateLabel(b) {
  const dl = S.downloads[b.id];
  if (dl) return dl.uploading ? "Sending" + (dl.progress ? " " + Math.round(dl.progress * 100) + "%" : "") : dl.transcribing ? "Syncing " + Math.round((dl.progress || 0) * 100) + "%" : "Working";
  if (!b.has_text && !b.track_count) return b.src_epub ? "Preparing" : "No files";
  if (!b.has_text) return b.src_epub ? "Preparing" : "No text";
  // a plain ebook is not "incomplete", nor is one that was only filed under the series it names
  if (!b.track_count) return b.wanted || (b.collection && b.collection !== b.series_applied) ? "No audio" : "";
  if (!b.has_audio) return `Audio ${b.audio_ready}/${b.track_count}`;
  if (!(b.has_sync && b.status === "ready")) return "Not synced";
  return "";
}
function progressOf(b) {
  const p = b.position || {};
  if (b.duration && p.time) return Math.min(1, p.time / b.duration);
  if (b.word_count && p.word) return Math.min(1, p.word / b.word_count);
  return 0;
}
function hue(s) { let h = 0; for (const c of String(s)) h = (h * 31 + c.charCodeAt(0)) % 360; return h; }

function tile(b) {
  const img = thumbUrl(b), label = stateLabel(b), usable = b.has_text || b.audio_ready > 0;
  const face = img ? `<img loading="lazy" src="${img}" alt="">`
    : `<span class="made" style="--h:${hue(b.title)}"><b>${esc(b.title)}</b><i>${esc(b.author || "")}</i></span>`;
  return `<button class="tile ${usable ? "" : "ghost"}" data-id="${b.id}" title="${esc(b.title)}">
    <span class="prog"><i style="width:${Math.round(progressOf(b) * 100)}%"></i></span>
    <span class="cover3d">${face}${b.track_count && b.has_text ? '<span class="both" title="Text and audio">&#9835;</span>' : b.track_count ? '<span class="both">&#9835;</span>' : ""}</span>
    ${label ? `<span class="tag">${label}</span>` : ""}
  </button>`;
}
function shelf(books) { return `<div class="shelf">${books.map(tile).join("")}</div>`; }
/** Pad the last row of each shelf so its plank runs the full width. */
function fillShelves() {
  for (const el of document.querySelectorAll(".shelf")) {
    const cols = getComputedStyle(el).gridTemplateColumns.split(" ").length, n = el.querySelectorAll(".tile").length;
    for (let i = 0; i < (cols - (n % cols)) % cols; i++) el.insertAdjacentHTML("beforeend", '<span class="tile filler"></span>');
  }
}

function renderLibrary() {
  const all = (S.lib = JSON.parse(Native.library()));
  const box = $("#books");
  $("#lookup-on").checked = Native.lookupEnabled();
  $("#auto-epubs").checked = Native.autoEpubs();
  $("#auto-sync").checked = Native.autoSync();
  try { $("#auto-fetch").checked = Native.autoFetch(); } catch (e) {}
  drawUpdate();
  if ($("#lib-sort").value !== prefs.libSort) sortChoices($("#lib-sort"), prefs.libSort);
  $("#view-toggle").textContent = prefs.libView === "shelf" ? "List" : "Shelf";
  const q = $("#lib-filter").value.trim().toLowerCase();
  let list = q ? all.filter((b) => (b.title + " " + (b.author || "") + " " + (b.collection || "")).toLowerCase().includes(q)) : all.slice();
  const draw = prefs.libView === "shelf" ? shelf : (books) => books.map(bookCard).join("");
  if (!all.length) {
    box.innerHTML = `<div class="empty">No books here yet.<br><br><b>Add a book</b> puts a title on your shelf. BookSync then looks for its ebook and audio on this phone and attaches them.<br><br>Or switch on <b>Add every ebook on this phone</b> below.</div>`;
  } else if (!list.length) {
    box.innerHTML = `<div class="empty">Nothing matches "${esc(q)}".</div>`;
  } else {
    box.innerHTML = arrangeBooks(list, prefs.libSort, false).map((g) => {
      if (!g.name) return draw(g.books);
      const note = prefs.libSort === "series" && g.key ? `${g.books.filter((b) => !stateLabelPlain(b)).length} of ${g.books.length} complete` : countOf(g.books.length);
      return `<div class="coll"><h2>${esc(g.name)}</h2><span class="hint">${note}</span></div>` + draw(g.books);
    }).join("");
  }
  fillShelves();
  if (visible("details")) drawDetails();
}
/** Completeness without the passing "sending/syncing" states. */
function stateLabelPlain(b) { return missingLabel(b) || syncLabel(b); }

let pressTimer = 0, longPressed = false;
$("#books").addEventListener("pointerdown", (e) => {
  const t = e.target.closest(".tile[data-id]"); if (!t) return;
  longPressed = false;
  pressTimer = setTimeout(() => { longPressed = true; openDetails(t.dataset.id); }, 550); // press and hold = details
});
for (const ev of ["pointerup", "pointerleave", "pointercancel", "scroll"]) $("#books").addEventListener(ev, () => clearTimeout(pressTimer), true);
$("#books").addEventListener("contextmenu", (e) => e.preventDefault());
$("#books").onclick = (e) => {
  const t = e.target.closest(".tile[data-id]");
  if (t) {
    if (longPressed) return;
    const b = S.lib.find((x) => x.id === t.dataset.id);
    if (b && (b.has_text || b.audio_ready > 0)) openBook(b.id); else openDetails(t.dataset.id);
    return;
  }
  const card = e.target.closest(".book"); if (!card) return;
  const id = card.dataset.id;
  if (e.target.closest(".open")) openBook(id);
  else if (e.target.closest(".addfiles")) openLocal(id);
  else if (e.target.closest(".more") || e.target.closest(".thumb")) openDetails(id);
};
$("#lib-sort").onchange = (e) => { prefs.libSort = e.target.value; applyPrefs(); renderLibrary(); };
$("#view-toggle").onclick = () => { prefs.libView = prefs.libView === "shelf" ? "list" : "shelf"; applyPrefs(); renderLibrary(); };
$("#lib-filter").oninput = () => renderLibrary();
$("#open-last").onchange = (e) => { prefs.openLast = e.target.checked; applyPrefs(); };
$("#lookup-on").onchange = (e) => Native.setLookup(e.target.checked);
$("#auto-sync").onchange = (e) => Native.setAutoSync(e.target.checked);
$("#auto-fetch").onchange = (e) => Native.setAutoFetch(e.target.checked);

// ---- the app itself: a newer one is fetched from the PC with the book list (Updater.kt)
function drawUpdate() {
  let u = null;
  try { $("#auto-update").checked = Native.autoUpdate(); u = JSON.parse(Native.updateInfo() || "null"); } catch (e) {}
  $("#update-bar").classList.toggle("hidden", !u);
  if (u) $("#update-text").textContent = `BookSync ${u.version} has arrived from your PC.` + UPDATE_HOW[u.how];
}
const UPDATE_HOW = {
  auto: " It installs when you leave the app.",
  first: " Tap Update now. Android asks once to let BookSync install it; later updates go in by themselves.",
  ask: " Tap Update now to install it.",
};
function onUpdate(data) {
  drawUpdate();
  if (data.fresh) toast(`BookSync ${data.version} has arrived from your PC. ` +
    (data.how === "auto" ? "It installs when you leave the app." : "Go to the shelf and tap Update now to install it."), 8000);
}
$("#update-now").onclick = () => { toast("Installing the update. BookSync closes when it is in: open it again.", 9000); Native.installUpdate(); };
$("#auto-update").onchange = (e) => { Native.setAutoUpdate(e.target.checked); drawUpdate(); };
$("#auto-epubs").onchange = (e) => {
  if (e.target.checked && !Native.hasFileAccess()) { e.target.checked = false; toast("Allow file access first.", 5000); openLocal(null); return; }
  Native.setAutoEpubs(e.target.checked);
  if (e.target.checked) toast("Looking for ebooks on this phone…", 5000);
};
window.addEventListener("resize", () => { if (visible("library") && prefs.libView === "shelf") renderLibrary(); });

function onScanning(d) {
  $("#scan-status").textContent = d.on ? (d.text || "Looking for your books' files on this phone…") : "";
}
function onMatched(d) {
  const parts = [];
  if (d.added) parts.push(`${d.added} ebook(s) added`);
  if (d.texts) parts.push(`${d.texts} ebook(s) matched to your books`);
  if (d.audios) parts.push(`${d.audios} audiobook(s) matched to your books`);
  if (parts.length) toast(parts.join(" · "), 6000);
  if (visible("local") && !S.attachTo) drawLoose();
}

function onDownload(d) {
  const quiet = bulk.ids.has(d.id);
  if (d.done || d.error) {
    delete S.downloads[d.id];
    if (!quiet) toast(d.done ? d.message || "Done." : "Failed: " + d.error, d.done ? 5000 : 8000);
    else {
      bulk.ids.delete(d.id);
      if (d.done) bulk.ok++; else bulk.failed.push(d.error);
      if (!bulk.ids.size) {
        toast(`${countOf(bulk.ok)} downloaded.` + (bulk.failed.length ? ` ${bulk.failed.length} failed: ${bulk.failed[0]}` : ""), bulk.failed.length ? 10000 : 6000);
        bulk.ok = 0; bulk.failed = [];
      }
    }
    if (d.done) refreshOpenBook(d.id);
  } else { S.downloads[d.id] = d; if (d.transcribing) refreshOpenBookQuiet(d.id); }
  syncScreenOn();
  if (d.done || d.error || !quiet) { if (visible("library")) renderLibrary(); if (visible("remote")) markRemote(); }
  else redrawSoon(); // several at once report often: draw at most a few times a second
}
let redrawTimer = 0;
function redrawSoon() {
  if (redrawTimer) return;
  redrawTimer = setTimeout(() => { redrawTimer = 0; if (visible("library")) renderLibrary(); if (visible("remote")) markRemote(); }, 300);
}

/** New text or sync data arrived for a book: if it is the one open, pick it up. */
async function refreshOpenBook(id) {
  Native.reload(id);
  if (!S.book || S.book.id !== id) return;
  const fresh = JSON.parse(Native.meta(id));
  if (S.noText && fresh.chapters && fresh.chapters.length) { closeReader(); openBook(id); return; } // its text just arrived
  const lib = JSON.parse(Native.library()).find((b) => b.id === id) || {};
  Object.assign(S.book, fresh, { audio_ready: lib.audio_ready || 0, has_cover: lib.has_cover });
  await loadAlignment();
  updateStatusChip();
}
let lastQuiet = 0;
function refreshOpenBookQuiet(id) { // partial sync arrives while the PC works: pick it up now and then
  if (!S.book || S.book.id !== id || Date.now() - lastQuiet < 60000) return;
  lastQuiet = Date.now(); loadAlignment();
}

// ================================================================== BOOK DETAILS (what it has, what it lacks)
function openDetails(id) { S.detailId = id; drawDetails(); openSheet("details"); }
function drawDetails() {
  const b = (S.lib || []).find((x) => x.id === S.detailId);
  if (!b) { $("#details").classList.add("hidden"); return; }
  const dl = S.downloads[b.id];
  const cover = coverUrl(b);
  const ok = (yes, text) => `<span class="${yes ? "yes" : "no"}">${yes ? "✓" : "✗"}</span> ${text}`;
  const textRow = b.has_text ? ok(true, `On this phone (${Math.max(1, Math.ceil(b.word_count / WPP))} pages)`)
    : b.src_epub ? ok(false, "Preparing the text…") : ok(false, "Missing");
  const audioRow = b.has_audio ? ok(true, `${b.track_count} file(s), ${fmt(b.duration)}`)
    : b.track_count ? ok(false, `${b.audio_ready} of ${b.track_count} files on this phone`) : ok(false, "Missing");
  const syncRow = !b.has_text || !b.track_count ? ok(false, "Needs both the text and the audio")
    : b.has_sync && b.status === "ready" ? ok(true, "Text and audio are synced")
    : b.has_sync ? ok(false, "Partly synced: the PC is still transcribing") : ok(false, "Not synced yet");
  const pcRow = !b.on_pc ? "Not sent to the PC" : b.audio_released ? "PC keeps only the small sync data; the audio is here"
    : b.track_count ? "PC still holds a copy of the audio" : "PC has the text";
  const canSync = b.has_text && b.src_epub && b.has_audio && !(b.has_sync && b.status === "ready") && !dl;
  $("#details-body").innerHTML = `
    <div class="detail-head">
      <div class="thumb big" ${cover ? `style="background-image:url('${cover}')"` : ""}></div>
      <div><div class="now-title">${esc(b.title)}</div>
        <div class="hint">${esc(b.author || "Unknown author")}${b.year ? " · " + b.year : ""}</div>
        ${b.narrator ? `<div class="hint">Narrated by ${esc(b.narrator)}</div>` : ""}</div>
    </div>
    ${!b.has_text || !b.track_count ? '<p class="hint">BookSync keeps looking on this phone for this book\'s missing files and attaches them when they appear.</p>' : ""}
    <div class="card checklist">
      <div><b>Text</b><span>${textRow}</span></div>
      <div><b>Audio</b><span>${audioRow}</span></div>
      <div><b>Sync</b><span>${syncRow}</span></div>
      <div><b>PC</b><span>${pcRow}</span></div>
      ${dl ? `<div class="bar"><i style="width:${Math.round((dl.progress || 0) * 100)}%"></i></div><div class="msg">${esc(dl.stage || "")}</div>` : ""}
    </div>
    <div class="stack">
      ${b.has_text || b.audio_ready ? '<button class="primary" data-act="open">Open</button>' : ""}
      ${!b.has_text || !b.has_audio ? '<button data-act="files">Choose its files by hand</button>' : ""}
      ${canSync ? '<button data-act="sync">Sync with PC</button>' : ""}
      ${b.on_pc && !dl ? '<button data-act="update">Update from PC</button>' : ""}
      ${Native.lookupEnabled() ? '<button data-act="series">Find the rest of the series online</button>' : ""}
    </div>
    <form id="coll-form" class="card">
      <b>Collection</b>
      <div class="row">
        <input name="collection" class="grow" placeholder="None" value="${esc(b.collection || "")}" list="coll-names" autocorrect="off">
        <input name="pos" class="num" inputmode="decimal" placeholder="No." value="${b.series_pos != null ? +b.series_pos : ""}">
        <button type="submit">Save</button>
      </div>
      <datalist id="coll-names">${[...new Set(S.lib.map((x) => x.collection).filter(Boolean))].map((n) => `<option value="${esc(n)}">`).join("")}</datalist>
    </form>
    <div class="stack"><button class="danger" data-act="delete">Remove from BookSync</button></div>`;
}
$("#details-body").onclick = (e) => {
  const act = e.target.closest("[data-act]")?.dataset.act, id = S.detailId; if (!act) return;
  const b = S.lib.find((x) => x.id === id);
  if (act === "open") { closeSheets(); if (!S.book || S.book.id !== id) { if (S.book) closeReader(); openBook(id); } }
  else if (act === "files") { closeSheets(); if (S.book) closeReader(); openLocal(id); }
  else if (act === "sync") { S.downloads[id] = { stage: "Connecting…" }; Native.syncWithPc(id); renderLibrary(); }
  else if (act === "update") { S.downloads[id] = { stage: "Connecting…" }; Native.download(id); renderLibrary(); }
  else if (act === "series") { toast("Looking up the series…", 8000); Native.lookupSeries(id); }
  else if (act === "delete") {
    if (confirm(`Remove "${b.title}" from BookSync on this phone?\n\nYour own ebook and audio files are not deleted.`)) {
      closeSheets();
      if (S.book && S.book.id === id) { closeReader(); show("library"); }
      Native.deleteBook(id);
    }
  }
};
$("#details-body").addEventListener("submit", (e) => {
  e.preventDefault();
  const f = e.target, name = f.collection.value.trim(), pos = parseFloat(f.pos.value);
  Native.editBook(S.detailId, JSON.stringify({ collection: name || null, series_pos: name && isFinite(pos) ? pos : null }));
  toast(name ? `In "${name}".` : "Removed from its collection.");
  renderLibrary();
});

// ================================================================== SERIES (rest of the series as placeholders)
function onSeries(d) {
  if (d.error) { toast("Series lookup failed: " + d.error, 6000); return; }
  if (!d.series || !d.series.length) {
    toast("Wikidata doesn't list this book as part of a series. You can still type a collection name here and add the other books with Add a book.", 9000);
    return;
  }
  $("#toast").classList.add("hidden");
  S.seriesFound = d.series;
  const mine = new Set(S.lib.map((b) => titleKey(b.title)));
  $("#series-body").innerHTML = d.series.map((s, k) => {
    const missing = s.books.filter((b) => !mine.has(titleKey(b.title))).length;
    return `<div class="card"><div class="now-title">${esc(s.name)}</div>
      <div class="hint">${s.books.length} books · ${s.books.length - missing} in your library · ${missing} to add as missing</div>
      <div class="series-list">${s.books.map((b) => `<div><span class="pos">${+b.pos}</span><span class="grow">${esc(b.title)}${b.year ? ` <small>${b.year}</small>` : ""}</span>
        <small class="${mine.has(titleKey(b.title)) ? "yes" : "no"}">${mine.has(titleKey(b.title)) ? "in your library" : "will be added"}</small></div>`).join("")}</div>
      <button class="primary wide" data-k="${k}">Create this collection</button></div>`;
  }).join("") + `<p class="hint">New books are added with title, author and cover art, marked as missing their audio and text.</p>`;
  $("#details").classList.add("hidden");
  openSheet("series");
}
$("#series-body").onclick = (e) => {
  const btn = e.target.closest("[data-k]"); if (!btn) return;
  const s = S.seriesFound[+btn.dataset.k];
  closeSheets(); toast(`Creating "${s.name}"…`, 6000);
  Native.createCollection(JSON.stringify(s));
};

// ================================================================== ADD A BOOK (placeholder)
$("#add-book").onclick = () => {
  const on = Native.lookupEnabled();
  $("#add-search").classList.toggle("hidden", !on);
  $("#add-results").innerHTML = "";
  $("#add-status").textContent = "";
  show("add");
  if (on) $("#add-q").focus();
};
$("#add-search").onsubmit = (e) => {
  e.preventDefault();
  const q = $("#add-q").value.trim(); if (q.length < 2) return;
  $("#add-q").blur();
  $("#add-status").textContent = "Searching Open Library…";
  $("#add-results").innerHTML = "";
  Native.lookupSearch(q);
};
function onLookup(d) {
  if (!visible("add")) return;
  if (d.error) { $("#add-status").textContent = "Search failed: " + d.error; return; }
  S.lookupResults = d.results;
  $("#add-status").textContent = d.results.length ? `${d.results.length} result(s) for "${d.query}"` : `Nothing found for "${d.query}". You can add it by hand below.`;
  drawLookup();
}
function drawLookup() {
  const mine = new Set(JSON.parse(Native.library()).map((b) => titleKey(b.title)));
  $("#add-results").innerHTML = (S.lookupResults || []).map((r, i) => `<div class="book" data-i="${i}">
    <div class="thumb" ${r.thumb_url ? `style="background-image:url('${esc(r.thumb_url)}')"` : ""}></div>
    <div class="body"><h3>${esc(r.title)}</h3><div class="by">${esc(r.author || "Unknown author")}${r.year ? " · " + r.year : ""}</div>
      <div class="actions">${mine.has(titleKey(r.title)) ? '<span class="hint">In your library</span>' : '<button class="primary add">Add</button>'}</div></div></div>`).join("");
}
$("#add-results").onclick = (e) => {
  const card = e.target.closest(".book"); if (!card || !e.target.closest(".add")) return;
  const r = S.lookupResults[+card.dataset.i];
  Native.addPlaceholder(JSON.stringify(r));
  toast(`"${r.title}" added. It's marked as missing audio and text.`);
  drawLookup();
};
$("#add-manual").onsubmit = (e) => {
  e.preventDefault();
  const f = e.target, title = f.title.value.trim(); if (!title) return;
  Native.addPlaceholder(JSON.stringify({ title, author: f.author.value.trim() }));
  f.reset(); toast(`"${title}" added.`);
  show("library"); renderLibrary();
};

// ================================================================== GET FROM PC
$("#get-books").onclick = () => {
  const s = JSON.parse(Native.server());
  const f = $("#server-form");
  f.url.value = s.url; f.code.value = s.code;
  show("remote");
  if (s.url && s.code) connect();
};
$("#server-form").onsubmit = (e) => { e.preventDefault(); connect(); };
function connect() {
  const f = $("#server-form");
  Native.setServer(f.url.value, f.code.value);
  $("#remote-status").textContent = "Connecting…";
  $("#remote-books").innerHTML = "";
  $("#remote-bar").classList.add("hidden");
  Native.listRemote();
}
let remoteList = [];
function renderRemote(data) {
  if (data.error) { $("#remote-status").textContent = data.error; return; }
  remoteList = data.books;
  $("#remote-status").textContent = remoteList.length ? `${remoteList.length} book(s) on the PC.` : "No books on the PC yet: import one there, or use Find on this phone.";
  markRemote();
}
/** PC book id -> this phone's copy of it (the ids differ for books that started on the phone). */
function localByPc() {
  const m = new Map();
  for (const x of JSON.parse(Native.library())) if (x.on_pc) m.set(x.pc_id || x.id, x);
  return m;
}
/** What the PC's copy of a book would add here: "new", "update" (it has gained text, audio or its sync), or "". */
function remoteNeeds(b, mine) {
  if (!mine) return "new";
  const text = b.word_count > 0 && !mine.has_text;
  const audio = (b.duration || 0) > (mine.duration || 0) + 1;
  const files = !b.audio_released && (mine.audio_ready || 0) < (mine.track_count || 0);
  const synced = b.status === "ready" && mine.status !== "ready";
  return text || audio || files || synced ? "update" : "";
}
function markRemote() {
  const mine = localByPc();
  const idOf = (b) => (mine.get(b.id) || b).id;
  const todo = remoteList.filter((b) => remoteNeeds(b, mine.get(b.id)) && !S.downloads[idOf(b)]);
  const all = $("#remote-all");
  $("#remote-bar").classList.toggle("hidden", !remoteList.length);
  if ($("#remote-sort").value !== prefs.remoteSort) sortChoices($("#remote-sort"), prefs.remoteSort, "recent");
  all.disabled = !todo.length;
  all.textContent = todo.length ? `Download all (${todo.length})` : bulk.ids.size ? `Downloading: ${bulk.ids.size} to go` : "All on this phone";
  all.title = "Fetches every book this phone doesn't have yet, and the ones the PC has since added to";
  const card = (b) => {
    const have = mine.get(b.id), dl = S.downloads[idOf(b)], needs = remoteNeeds(b, have);
    const pct = Math.round((b.progress || 0) * 100);
    const state = !b.duration ? "Text only" : !b.word_count ? "Audio only" : b.status === "ready" ? `Synced (${Math.round(b.coverage * 100)}% exact matches)`
      : b.status === "error" ? "Transcription failed on the PC" : `PC is transcribing: ${pct}%`;
    const here = !have ? "" : needs ? "The PC has more of this book than this phone" : "On this phone";
    return `<div class="book" data-id="${b.id}"><div class="body">
      <h3>${esc(b.title)}</h3>${b.author || b.series ? `<div class="by">${esc([b.author, b.series ? b.series + (b.series_index != null ? " " + +b.series_index : "") : ""].filter(Boolean).join(" · "))}</div>` : ""}
      <div class="facts">${b.duration ? fmt(b.duration) + " audio · " : ""}${state}</div>
      ${here ? `<div class="badges"><span class="badge ${needs ? "miss" : ""}">${here}</span></div>` : ""}
      ${b.audio_released ? '<div class="hint">The PC has already handed this book\'s audio to a phone.</div>' : ""}
      ${dl ? `<div class="bar"><i style="width:${Math.round((dl.progress || 0) * 100)}%"></i></div><div class="msg">${esc(dl.stage || "")}</div>` : ""}
      <div class="actions"><button class="${needs ? "primary " : ""}get" ${dl ? "disabled" : ""}>${!have ? "Download to phone" : needs ? "Update on this phone" : "Download again"}</button></div>
    </div></div>`;
  };
  $("#remote-books").innerHTML = arrangeBooks(remoteList, prefs.remoteSort, true).map((g) =>
    (g.name ? `<div class="coll"><h2>${esc(g.name)}</h2><span class="hint">${countOf(g.books.length)}</span></div>` : "") + g.books.map(card).join("")).join("")
    + (remoteList.length ? '<div class="hint">Audio already on this phone is used where it is. Once the phone has all of a book you sent from it, the PC deletes its copy.</div>' : "");
}
function startDownload(id, stage) { S.downloads[id] = { stage }; Native.download(id); }
$("#remote-books").onclick = (e) => {
  const card = e.target.closest(".book");
  if (!card || !e.target.closest(".get")) return;
  startDownload((localByPc().get(card.dataset.id) || { id: card.dataset.id }).id, "Connecting…");
  markRemote();
};
$("#remote-all").onclick = () => {
  const mine = localByPc();
  const todo = remoteList.filter((b) => remoteNeeds(b, mine.get(b.id))).map((b) => (mine.get(b.id) || b).id).filter((id) => !S.downloads[id]);
  if (!todo.length) return;
  for (const id of todo) { bulk.ids.add(id); startDownload(id, "Waiting for its turn…"); }
  syncScreenOn();
  toast(`Downloading ${countOf(todo.length)}, three at a time. Keep BookSync open until they are in.`, 7000);
  markRemote();
};
$("#remote-sort").onchange = (e) => { prefs.remoteSort = e.target.value; applyPrefs(); markRemote(); };

// ================================================================== FILES ON THIS PHONE
// Normally nothing to do here: files are matched to books in the background. This screen
// shows what was found that belongs to no book yet, and lets you pick a book's files by hand.
$("#find-local").onclick = () => openLocal(null);
$("#rescan").onclick = () => { if (S.attachTo) startScan(true); else { Native.matchNow(); $("#loose-status").textContent = "Scanning…"; } };
$("#grant-access").onclick = () => Native.requestFileAccess();
/** target = a book's id to choose files for by hand, or null to see what isn't in the library yet. */
function openLocal(target) {
  S.attachTo = target;
  S.pick = { epub: null, folder: null };
  S.looseAdded = new Set();
  $("#loose-filter").value = ""; $("#pick-filter").value = "";
  const b = target && (S.lib || []).find((x) => x.id === target);
  $("#local-heading").textContent = b ? `Files for "${b.title}"` : "Files on this phone";
  $("#local-intro").textContent = "Pick this book's ebook, its audiobook, or both. Audio plays from where it already is. "
    + "A book with both is sent to your PC over Wi-Fi to be synced.";
  show("local");
  const ok = Native.hasFileAccess();
  $("#access-card").classList.toggle("hidden", ok);
  $("#local-body").classList.toggle("hidden", !ok || !target);
  $("#loose-body").classList.toggle("hidden", !ok || !!target);
  if (!ok) return;
  if (target) startScan(); else { drawLoose(); Native.matchNow(); $("#loose-status").textContent = "Scanning…"; }
}
function onResume() { if (visible("local") && visible("access-card") && Native.hasFileAccess()) openLocal(S.attachTo); }

/** Every word typed must appear somewhere in the item's title, author, narrator, file name or folder. */
function fileMatches(item, query) {
  const words = query.toLowerCase().split(" ").filter(Boolean);
  if (!words.length) return true;
  const hay = [item.title, item.author, item.narrator, item.name, item.path].filter(Boolean).join(" ").toLowerCase();
  return words.every((w) => hay.includes(w));
}
function drawLoose() {
  const d = (S.loose = JSON.parse(Native.looseFiles()));
  const q = $("#loose-filter").value.trim();
  const added = S.looseAdded || (S.looseAdded = new Set());
  const epubs = d.epubs.map((e, i) => [e, i]).filter(([e]) => fileMatches(e, q));
  const audio = d.audio.map((f, i) => [f, i]).filter(([f]) => fileMatches(f, q));
  S.looseShown = epubs.map(([e]) => e).filter((e) => !added.has(e.path));
  $("#loose-status").textContent = q ? `${epubs.length} ebook(s) and ${audio.length} audiobook(s) match "${q}".`
    : d.epubs.length || d.audio.length ? `${d.epubs.length} ebook(s) and ${d.audio.length} audiobook(s) on this phone are not in your library.`
    : "Every ebook and audiobook found on this phone belongs to a book in your library.";
  const btn = (kind, i, path) => added.has(path) ? '<button disabled>Added</button>' : `<button class="primary" data-kind="${kind}" data-i="${i}">Add</button>`;
  $("#loose-epubs").innerHTML = epubs.map(([e, i]) =>
    `<div class="pick row-pick"><span class="grow"><span>${esc(e.title)}</span><small>${esc([e.author, mb(e.size)].filter(Boolean).join(" · "))}</small></span>${btn("epub", i, e.path)}</div>`).join("")
    || `<div class="hint">${q ? "No ebooks match." : "None."}</div>`;
  $("#loose-audio").innerHTML = audio.map(([f, i]) =>
    `<div class="pick row-pick"><span class="grow"><span>${esc(f.title)}</span><small>${esc([f.author, f.narrator ? "read by " + f.narrator : "", f.files + " file(s)", mb(f.size), f.copies > 1 ? f.copies + " identical copies on this phone" : ""].filter(Boolean).join(" · "))}</small></span>${btn("audio", i, f.path)}</div>`).join("")
    || `<div class="hint">${q ? "No audiobooks match." : "None."}</div>`;
  const all = $("#add-all-epubs");
  all.classList.toggle("hidden", S.looseShown.length < 2);
  all.textContent = q ? `Add these ${S.looseShown.length}` : "Add all";
}
$("#loose-filter").oninput = drawLoose;
$("#loose-body").onclick = (e) => {
  const btn = e.target.closest("button[data-kind]"); if (!btn) return;
  const d = S.loose, i = +btn.dataset.i;
  const item = btn.dataset.kind === "epub" ? d.epubs[i] : d.audio[i];
  if (btn.dataset.kind === "epub") Native.addFromPhone("", item.path, "", item.title);
  else Native.addFromPhone("", "", item.path, item.title);
  S.looseAdded.add(item.path);
  drawLoose();
};
$("#add-all-epubs").onclick = () => {
  const list = S.looseShown.slice();
  for (const e of list) { Native.addFromPhone("", e.path, "", e.title); S.looseAdded.add(e.path); }
  toast(`Adding ${list.length} ebooks…`, 5000);
  show("library"); renderLibrary();
};

// ---- choosing one book's files by hand
function startScan(force) {
  if (S.scan && !force) { renderScan(S.scan); return; }
  $("#local-status").textContent = "Looking through this phone…";
  $("#local-epubs").innerHTML = ""; $("#local-folders").innerHTML = "";
  Native.scanPhone();
}
function nameTokens(s) { return new Set(String(s).toLowerCase().split(/[^a-z0-9]+/).filter((t) => t.length > 2 && t !== "the")); }
function similarity(a, b) {
  const x = nameTokens(a), y = nameTokens(b);
  if (!x.size || !y.size) return 0;
  let hit = 0; for (const t of x) if (y.has(t)) hit++;
  return hit / Math.min(x.size, y.size);
}
function bestMatch(items, title) {
  let best = null, score = 0.5;
  items.forEach((it, k) => { const s = Math.max(similarity(title, it.title), similarity(title, it.name)); if (s > score) { score = s; best = k; } });
  return best;
}
function renderScan(data) {
  if (data.error) { $("#local-status").textContent = "Couldn't scan: " + data.error; return; }
  S.scan = data;
  data.epubs.sort((a, b) => a.title.localeCompare(b.title));
  data.folders.sort((a, b) => a.title.localeCompare(b.title));
  $("#local-status").textContent = `Found ${data.epubs.length} ebook(s) and ${data.folders.length} audiobook(s).`;
  const b = S.attachTo && (S.lib || []).find((x) => x.id === S.attachTo);
  if (b && S.pick.epub == null && S.pick.folder == null) { // suggest this book's files by its title
    if (!b.has_text) S.pick.epub = bestMatch(data.epubs, b.title);
    if (!b.track_count) S.pick.folder = bestMatch(data.folders, b.title);
  }
  drawPicks();
}
function drawPicks() {
  const d = S.scan, pk = S.pick, q = $("#pick-filter").value.trim();
  const shown = (list, picked) => list.map((x, i) => [x, i]).filter(([x, i]) => i === picked || fileMatches(x, q)); // the chosen one always stays in view
  const epubs = shown(d.epubs, pk.epub), folders = shown(d.folders, pk.folder);
  $("#local-epubs").innerHTML = epubs.length ? epubs.map(([e, i]) =>
    `<button class="pick ${pk.epub === i ? "on" : ""}" data-kind="epub" data-i="${i}"><span>${esc(e.title)}</span><small>${esc([e.author, e.name + ".epub", mb(e.size)].filter(Boolean).join(" · "))}</small></button>`).join("")
    : `<div class="hint">${q ? "No ebooks match." : "No .epub files found in shared storage."}</div>`;
  $("#local-folders").innerHTML = folders.length ? folders.map(([f, i]) =>
    `<button class="pick ${pk.folder === i ? "on" : ""}" data-kind="folder" data-i="${i}"><span>${esc(f.title)}</span><small>${esc([f.author, f.narrator ? "read by " + f.narrator : "", f.files + " file(s)", mb(f.size), f.copies > 1 ? f.copies + " identical copies" : "", f.path].filter(Boolean).join(" · "))}</small></button>`).join("")
    : `<div class="hint">${q ? "No audiobooks match." : "No audiobooks found in shared storage."}</div>`;
  const btn = $("#send-pc");
  btn.disabled = pk.epub == null && pk.folder == null;
  btn.textContent = pk.epub != null && pk.folder != null ? "Use both" : pk.epub != null ? "Use this ebook" : pk.folder != null ? "Use this audiobook" : "Pick an ebook or an audiobook";
}
$("#pick-filter").oninput = () => { if (S.scan) drawPicks(); };
$("#local-body").onclick = (e) => {
  const b = e.target.closest(".pick"); if (!b) return;
  const i = +b.dataset.i, kind = b.dataset.kind;
  S.pick[kind] = S.pick[kind] === i ? null : i; // tap again to unpick
  drawPicks();
};
$("#send-pc").onclick = () => {
  const d = S.scan, e = S.pick.epub != null ? d.epubs[S.pick.epub] : null, f = S.pick.folder != null ? d.folders[S.pick.folder] : null;
  Native.addFromPhone(S.attachTo || "", e ? e.path : "", f ? f.path : "", (e || f).title);
  S.pick = { epub: null, folder: null };
  show("library"); renderLibrary();
};

// ================================================================== READER
async function openBook(id, link) {
  const book = JSON.parse(Native.meta(id));
  if (!book) { toast("That book isn't on this phone."); return; }
  const lib = JSON.parse(Native.library()).find((b) => b.id === id) || {};
  book.chapters = book.chapters || []; book.tracks = book.tracks || [];
  book.word_count = book.word_count || 0; book.duration = book.duration || 0;
  book.audio_ready = lib.audio_ready || 0; book.has_cover = lib.has_cover;
  if (!book.toc || !book.toc.length) book.toc = book.chapters.map((c) => ({ title: c.title, word: c.start, level: 1 }));
  Object.assign(S, { book, ch: -1, chStart: 0, spans: [], nowWord: -1, following: true, textMoved: false, localTime: 0,
    page: 0, pages: 1, anchor: 0, found: null, wordsCache: {}, noText: !book.chapters.length, toldUnsynced: false,
    movedFrom: null, hold: null });
  S.highlights = JSON.parse(Native.highlights(id) || "[]");
  S.back = null; trail.word = -1;
  pillState = "";
  show("reader"); closeSheets();
  $("#aa-menu").classList.add("hidden");
  $("#r-book").textContent = book.title;
  $("#r-author").textContent = book.author || "";
  resetPanes();
  $("#reader").classList.toggle("no-text", S.noText);
  setChrome(S.noText); // a book with text opens full screen; tap the middle of the page for the controls
  if (S.noText) { // audio only: the player works, there is just nothing to read yet
    $("#r-chapter").textContent = book.title;
    $("#r-page").textContent = ""; $("#st-page").textContent = "";
    textEl.innerHTML = `<div class="empty">This book has no text yet.<br><br>You can listen to it now. When its ebook is on this phone, BookSync attaches it by itself.</div>`;
  }
  setGeometry(); pgSync(); updateStatusLine();
  arrange();
  await loadAlignment();
  updateStatusChip();

  P.poll();
  if (book.audio_ready && (!P.s.wants || P.s.book === id)) Native.open(id); // don't interrupt a different book that is playing
  Native.setSpeed(prefs.speed);

  let p = JSON.parse(Native.position(id));
  if (P.s.book === id) p = { ...p, time: P.s.time, source: P.s.wants ? "audio" : p.source };
  S.localTime = p.time || 0;
  if (link) await applyLink(link);
  else if (S.noText) { /* nothing to show */ }
  else if (p.source === "audio" && S.tArr) {
    const w = wordAtTime(p.time);
    await showWord(w >= 0 ? w : p.word, false, true);
    setNowWord(w);
  } else {
    await showWord(p.word || 0);
    S.textMoved = (p.word || 0) > 0;
  }
  updatePills(); updatePage(); updateAudioUI(true);
  trail.steps = 2; // the place a book opens at is a place being read
  tick();
  if (!S.noText && !localStorage.getItem("booksync-paged-hint")) {
    localStorage.setItem("booksync-paged-hint", "1");
    toast("Tap the right or left side (or swipe) to turn the page. Tap the middle for the controls.", 9000);
  }
}

function closeReader() {
  savePosition(true);
  S.book = null; PG.run++; pillState = "";
  measEl.innerHTML = ""; resetPanes(); htmlCache.clear();
  syncScreenOn();
  immersive(0);
  try { Native.pageKeys(false); } catch (e) {}
}

/** The controls over the page (and Android's own bars with them). Hidden, the page has the whole screen. */
let barsTimer = 0;
function setChrome(on, barsLater = false) {
  if (S.noText) on = true;
  S.chrome = on;
  $("#chrome-top").classList.toggle("hidden", !on);
  $("#chrome-bottom").classList.toggle("hidden", !on);
  $("#reader").classList.toggle("chrome-on", on);
  if (!on) { $("#aa-menu").classList.add("hidden"); $("#reader").classList.remove("arming"); }
  // Android's own bars can follow a moment later (see the tap handler): they take a while to
  // slide in, and a double tap would only make them flicker.
  clearTimeout(barsTimer);
  if (on && barsLater) barsTimer = setTimeout(() => { if (S.book && S.chrome) immersive(1); }, TAP_MS);
  else immersive(on ? 1 : 2);
  syncPageKeys();
  if (on) { updatePage(); updateAudioUI(true); updatePills(); }
  else syncRejoin();
}

function updateStatusChip() {
  const b = S.book;
  $("#r-status").textContent = S.noText ? "Audio only: no text yet" : !b.tracks.length ? "Text only: no audiobook yet"
    : S.tArr && b.status === "ready" ? "Synced"
    : S.tArr ? `Synced so far: ${Math.round((b.progress || 0) * 100)}%` : "Not synced yet";
}

async function loadAlignment() {
  const a = await fetch(`/books/${S.book.id}/alignment.json`).then((r) => r.json()).catch(() => null);
  if (!a || a.first == null) { S.tArr = null; buildAudioChapters(); return; }
  S.times = a.times; S.first = a.first; S.last = a.last;
  const arr = new Float64Array(a.times.length);
  let prev = a.times[a.first];
  for (let i = 0; i < arr.length; i++) {
    const t = a.times[i];
    if (t != null && i >= a.first) prev = t;
    arr[i] = i < a.first ? a.times[a.first] : prev;
  }
  S.tArr = arr;
  buildAudioChapters();
}

// ---------------------------------------------------------------- chapters (text)
function chapterOf(word) {
  const chs = S.book.chapters;
  let lo = 0, hi = chs.length - 1;
  while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (chs[mid].start <= word) lo = mid; else hi = mid - 1; }
  return lo;
}
const htmlCache = new Map();
function chapterHtml(n) {
  const id = S.book.id, key = id + "/" + n;
  if (htmlCache.has(key)) return Promise.resolve(htmlCache.get(key));
  return fetch(`/books/${id}/chapters/${String(n).padStart(4, "0")}.html`).then((r) => r.text())
    .then((html) => {
      html = html.replace(/src="res\//g, `src="/books/${id}/res/`);
      htmlCache.set(key, html);
      if (htmlCache.size > 8) htmlCache.delete(htmlCache.keys().next().value);
      return html;
    });
}
/** One chapter is on screen at a time. Loads queue up, so two callers never lay out half a chapter each. */
let chapterQueue = Promise.resolve();
function loadChapter(n) { return (chapterQueue = chapterQueue.then(() => putChapter(n)).catch(() => {})); }
async function putChapter(n) {
  if (!S.book || S.noText || n === S.ch) return;
  // a neighbour that is already laid out only has to change roles
  if (n === S.ch + 1 && loaded(NEXT, n)) { crossInto(NEXT, 0, false); return; }
  if (n === S.ch - 1 && loaded(PREV, n)) { crossInto(PREV, 0, false); return; }
  const book = S.book, html = await chapterHtml(n);
  if (S.book !== book) return;
  // The chapter's pictures are loaded off screen first: their sizes decide where the page breaks
  // fall, and the page must not jump after it is shown.
  const next = document.createElement("div");
  next.innerHTML = html;
  await picturesIn(next, 400);
  if (S.book !== book) return;
  dropPane(PREV); dropPane(NEXT);
  CUR.el.replaceChildren(...next.childNodes);
  CUR.ch = n; CUR.book = book.id;
  CUR.pane.style.display = "";
  CUR.pages = columnsIn(CUR.el);
  adopt(0);
  peekSoon();
}
/** Show the page that holds this word. */
async function showWord(word, slide = false, byNarrator = false) {
  if (S.noText) return;
  word = Math.max(0, Math.min(word, S.book.word_count - 1));
  await loadChapter(chapterOf(word));
  S.anchor = word;
  setPage(pageOfSpan(S.spans[word - S.chStart]), slide);
  updatePage();
  trailAt(topVisibleWord(), byNarrator);
}
/** Move the page somewhere. audio:true also moves the narrator there. */
async function gotoWord(word, { audio = false, flash = 0 } = {}) {
  if (flash) S.found = { start: word, len: flash, until: Date.now() + 6000 };
  const t = audio ? timeOfWord(word) : null;
  await showWord(word, false, t != null);
  paintFound();
  if (audio && t != null) {
    P.seek(Math.max(0, t - 0.1));
    S.textMoved = false; S.following = true;
    setNowWord(wordAtTime(t));
    holdPage(word);
  } else {
    if (audio) toast(notSyncedMsg(), 5000);
    onUserMovedText();
  }
  updatePills();
}

// ---------------------------------------------------------------- pages
/* A chapter is laid out as columns one screen wide (see .pagetext in style.css); page p of the
 * chapter is column p. PG holds how many pages each chapter has at this text size and screen
 * size, so the book has real page numbers: exact for chapters already laid out, estimated from
 * their word counts until the background pass (pgMeasure) has been through them. */
const PG = { book: "", key: "", counts: [], base: [0], total: 1, exact: false, wpp: WPP, run: 0, w: 1, h: 0 };

function setGeometry() {
  const cs = getComputedStyle(textEl), r = scroller.getBoundingClientRect();
  PG.w = r.width || 1; PG.h = r.height;
  document.documentElement.style.setProperty("--pw", PG.w + "px"); // one page = one column = this wide
  document.documentElement.style.setProperty("--ph", Math.max(100, r.height - parseFloat(cs.paddingTop) - parseFloat(cs.paddingBottom)) + "px");
}
function columnsIn(el) { return Math.max(1, Math.ceil((el.scrollWidth - 1) / PG.w)); }
/** Resolves when the pictures in el have their sizes (or after ms, whichever is first). */
function picturesIn(el, ms) {
  const imgs = Array.from(el.querySelectorAll("img")).filter((i) => !i.complete);
  if (!imgs.length) return Promise.resolve();
  return Promise.race([Promise.all(imgs.map((i) => i.decode().catch(() => {}))), new Promise((r) => setTimeout(r, ms))]);
}
function layoutPages() {
  CUR.pages = S.pages = columnsIn(textEl);
  if (PG.counts[S.ch] !== S.pages) { PG.counts[S.ch] = S.pages; pgRebuild(); pgSave(); }
}
function pgSave() {
  try { localStorage.setItem("booksync-pages-" + S.book.id, JSON.stringify({ key: PG.key, counts: PG.counts })); } catch (e) {}
}
function pageOfSpan(el) {
  const r = el && el.getClientRects()[0];
  return r ? Math.max(0, Math.floor((r.left - textEl.getBoundingClientRect().left) / PG.w)) : 0;
}
/** First word on the page being shown. */
function topVisibleWord() {
  const spans = S.spans;
  if (!spans.length) return S.chStart;
  const base = textEl.getBoundingClientRect().left;
  let lo = 0, hi = spans.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1, r = spans[mid].getClientRects()[0];
    if (r && Math.floor((r.left - base) / PG.w) >= S.page) hi = mid; else lo = mid + 1;
  }
  return S.chStart + lo;
}
/* ---- the strip: the chapter being read and its two neighbours lie side by side in one strip,
 * [chapter before][this chapter][chapter after], inside a sideways-scrolling "track". Turning a
 * page IS scrolling that track by one screen, and Android's own scrolling does every bit of
 * the movement: it follows the finger, flings and snaps to a page on its own thread at the
 * screen's full refresh rate. (Moving the page from script is held to 60 frames a second on
 * 120 Hz screens by newer WebViews, and looked jittery.) Script only decides where to go.
 *
 * While a finger is swiping, nothing that is in the strip may move: the scrolling is Android's,
 * and a page that jumped under it would show. So chapters are only ever added at the two ends
 * then. The right end is free. At the left end the strip keeps `pad` empty page-widths in
 * front of its first chapter, room for the chapter before it; and a chapter dropped from the
 * left leaves its room behind, empty. When the page is at rest, arrange() tidies all of it.
 *
 * S.page is always the page of the current chapter that is, or is about to be, on screen. */
let scrolling = false, touching = false, byFinger = false, pendingArrange = false, shownIdx = -1;
let pad = 0, snapFirst = 0; // empty page-widths at the left of the strip; where the snap points start
let crossedMoving = false, lastDir = 1, peekRun = 0;
let slide = null; // a tap's page turn under way (see slideBy)
const TURN_MS = 200;
let swipeBegan = 0, peekTimer = 0;
const HAS_SCROLLEND = "onscrollend" in window;

function loaded(k, ch) { return !!S.book && ch >= 0 && k.ch === ch && k.book === S.book.id && k.pages > 0; }
/** Pages of the chapter before / after that are in the strip right now. */
function leftPages() { return PREV.placed && loaded(PREV, S.ch - 1) ? PREV.pages : 0; }
function rightPages() { return NEXT.placed && loaded(NEXT, S.ch + 1) ? NEXT.pages : 0; }
/** The place in the strip that is on screen: 0 is the first page in it (after the empty room). */
function indexNow() { return Math.round(track.scrollLeft / PG.w) - pad; }
/** Which chapter and page a place in the strip is. */
function posAt(idx) {
  const lp = leftPages();
  if (idx < lp) return [S.ch - 1, idx];
  if (idx >= lp + S.pages) return [S.ch + 1, idx - lp - S.pages];
  return [S.ch, idx - lp];
}
function jump(idx) {
  const left = (pad + idx) * PG.w;
  if (Math.abs(track.scrollLeft - left) >= 0.5) track.scrollLeft = left;
}
/** Is the strip being moved (a finger, a fling, a tap's slide)? Nothing in it may move then. */
function moving() { return scrolling || touching || !!slide; }
/** Room to keep at the left of the strip: for the three chapters before `first`, the first one
 * in it, so that swiping back through several short chapters never runs out of it. */
function roomBefore(first) {
  if (!S.book || S.noText || S.ch < 0 || PG.book !== S.book.id) return 0;
  let room = 0;
  for (let n = first - 1; n >= 0 && n >= first - 3; n--) room += PG.counts[n] || Math.ceil(pgCount(n) * 1.5) + 2; // not counted yet: a generous guess
  return room;
}
function putPane(k, on, at, pages) {
  k.placed = on;
  k.pane.style.display = on ? "" : "none";
  if (on) { k.pane.style.left = at * PG.w + "px"; k.pane.style.width = pages * PG.w + "px"; }
}
/** Size the strip, and its snap points, to what is in it now. Moves nothing. */
function restrip() {
  const W = PG.w, total = leftPages() + S.pages + rightPages();
  strip.style.width = (pad + total) * W + "px";
  // One snap point per page: a swipe stops at the next page, never part-way and never two on.
  // (None in the empty room: a drag into it springs back.) They are added and taken away at
  // the end that changed, so the ones that stay keep their places.
  for (; snapFirst > pad; snapFirst--) snapsEl.prepend(document.createElement("i"));
  for (; snapFirst < pad && snapsEl.firstChild; snapFirst++) snapsEl.firstChild.remove();
  snapFirst = pad;
  while (snapsEl.childElementCount < total) snapsEl.appendChild(document.createElement("i"));
  while (snapsEl.childElementCount > total) snapsEl.lastChild.remove();
  snapsEl.style.left = pad * W + "px";
  shownIdx = -1;
}
/** Lay the panes out side by side and put the current page on screen. Must not run while the
 * strip is being moved: use arrangeSoon() from anything that isn't a direct jump. */
function arrange() {
  if (slide) finishSlide();
  const lp = loaded(PREV, S.ch - 1) ? PREV.pages : 0, rp = loaded(NEXT, S.ch + 1) ? NEXT.pages : 0;
  pad = roomBefore(S.ch - (lp ? 1 : 0));
  putPane(PREV, lp > 0, pad, lp); putPane(CUR, true, pad + lp, S.pages); putPane(NEXT, rp > 0, pad + lp + S.pages, rp);
  restrip();
  jump(lp + S.page);
}
function arrangeSoon() { if (moving()) pendingArrange = true; else arrange(); }
/** A neighbour chapter has been laid out: put it in the strip. Mid-swipe it goes on the end, or
 * into the empty room at the left if it fits; otherwise it waits for the page to be still. */
function placeNeighbour(k) {
  if (!moving()) { arrange(); return; }
  if (k === NEXT) putPane(k, true, pad + leftPages() + S.pages, k.pages);
  else if (k.pages <= pad) { pad -= k.pages; putPane(k, true, pad, k.pages); }
  else { pendingArrange = true; return; }
  restrip();
}
/** Take a neighbour chapter out of the strip. */
function unplace(k) {
  if (!moving()) { dropPane(k); arrange(); return; }
  if (k === PREV) pad += leftPages(); // its room stays, empty, so that nothing moves
  dropPane(k); restrip(); pendingArrange = true;
}
function dropPane(k) { k.ch = -1; k.pages = 0; k.placed = false; k.book = ""; k.el.replaceChildren(); k.pane.style.display = "none"; }
function resetPanes() {
  clearTimeout(peekTimer);
  PANES.forEach(dropPane);
  CUR = PANES[0]; PREV = PANES[1]; NEXT = PANES[2]; textEl = CUR.el;
  S.page = 0; S.pages = 1;
  arrange();
}
/** CUR holds a laid-out chapter: make it the one being read, showing `page`. Mid-swipe (`inPlace`)
 * the strip is left exactly as it lies. */
function adopt(page, inPlace = false) {
  textEl = CUR.el;
  S.ch = CUR.ch; S.chStart = S.book.chapters[S.ch].start;
  S.spans = textEl.getElementsByTagName("w");
  S.pages = CUR.pages; S.page = Math.max(0, Math.min(S.pages - 1, page));
  if (PG.counts[S.ch] !== S.pages) { PG.counts[S.ch] = S.pages; pgRebuild(); pgSave(); }
  $("#r-chapter").textContent = S.book.chapters[S.ch].title;
  if (inPlace) { restrip(); pendingArrange = true; } else arrange();
  if (S.nowWord >= 0) S.spans[S.nowWord - S.chStart]?.classList.add("now");
  paintHighlights(); paintFound();
  updatePage();
}
/** The page on screen belongs to the chapter before or after: that chapter becomes the current
 * one. Nothing is loaded and nothing moves on screen; the panes only swap roles, and the pane
 * left over is emptied for the next neighbour. `inPlace` is for a swipe still under way. */
function crossInto(k, page, byUser, inPlace = false) {
  const forward = k === NEXT, old = CUR;
  for (const el of old.el.querySelectorAll("w.now, w.mark, w.found")) el.classList.remove("now", "mark", "mark-end", "found");
  const free = forward ? PREV : NEXT;
  if (inPlace && forward) pad += leftPages(); // the chapter dropped from the left leaves its room behind
  if (forward) { PREV = old; NEXT = free; } else { NEXT = old; PREV = free; }
  CUR = k;
  dropPane(free);
  adopt(page, inPlace);
  if (byUser) {
    // mid-swipe the exact word waits until the page is still (landed)
    if (inPlace) { S.anchor = S.chStart; crossedMoving = true; } else { S.anchor = topVisibleWord(); trailAt(S.anchor); }
    onUserMovedText();
  }
  lastDir = forward ? 1 : -1;
  fillPeeks();
}
/** Resolves once nobody is scrolling or touching the page, or at once when it cannot wait. */
function calm(cannotWait) {
  return new Promise((res) => {
    (function wait() {
      if (!cannotWait() && (scrolling || touching || Date.now() - lastTouchAt < 300)) setTimeout(wait, 80); else res();
    })();
  });
}
function peekSoon() { clearTimeout(peekTimer); peekTimer = setTimeout(fillPeeks, 0); }
/** Load the chapters before and after into the two spare panes, ready to be scrolled into. */
async function fillPeeks() {
  const book = S.book, cur = S.ch, run = ++peekRun;
  if (!book || S.noText || cur < 0) return;
  const stale = () => run !== peekRun || S.book !== book || S.ch !== cur;
  for (const forward of lastDir > 0 ? [true, false] : [false, true]) { // the way the reader is going first
    const n = forward ? cur + 1 : cur - 1, k = forward ? NEXT : PREV;
    if (loaded(k, n)) continue;
    if (k.ch >= 0) unplace(k);
    if (n < 0 || n >= book.chapters.length) continue;
    const html = await chapterHtml(n).catch(() => null);
    if (stale()) return;
    if (html == null) continue;
    // Laying a chapter out is work better done while the page is still. But a reader swiping
    // fast, a page or two from that end of the chapter, would be stopped there until it is done.
    const near = () => { const p = indexNow() - leftPages(); return stale() || (forward ? p >= S.pages - 3 : p <= 2); };
    const tmp = document.createElement("div");
    tmp.innerHTML = html;
    await picturesIn(tmp, near() ? 300 : 1500);
    await calm(near);
    if (stale() || k !== (forward ? NEXT : PREV)) return;
    k.el.replaceChildren(...tmp.childNodes);
    k.ch = n; k.book = book.id; k.placed = false;
    // off to the left of the strip, out of reach, just to be measured
    Object.assign(k.pane.style, { display: "", left: -2 * PG.w + "px", width: PG.w + "px" });
    k.pages = columnsIn(k.el);
    placeNeighbour(k);
  }
}
/** Is there a page in that direction at all? */
function canTurn(dir) {
  const p = S.page + dir;
  return (p >= 0 && p < S.pages) || (S.ch + dir >= 0 && S.ch + dir < S.book.chapters.length);
}
/* A turn that doesn't come from a finger (a tap, a volume button, the narrator reaching the next
 * page) is a short slide of the whole strip. It is a CSS transition, which the engine runs by
 * itself at the screen's full rate; its own "smooth scroll" would do too, but takes over half a
 * second per page. When the slide arrives it is swapped, in one step, for a real scroll
 * position, so nothing shows. */
function finishSlide() {
  const s = slide;
  if (!s) return;
  slide = null;
  clearTimeout(s.timer);
  strip.removeEventListener("transitionend", s.onEnd);
  strip.style.transition = "none"; strip.style.transform = "";
  track.scrollLeft = s.to;
  s.done();
  if (pendingArrange && !scrolling && !touching) { pendingArrange = false; arrange(); }
}
/** Slide d pages along the strip. Resolves when it is there. */
function slideBy(d) {
  finishSlide();
  fastScreen();
  return new Promise((done) => {
    const s = slide = { to: (pad + indexNow() + d) * PG.w, done, timer: 0, onEnd: null };
    s.onEnd = (e) => { if (e.target === strip && e.propertyName === "transform") finishSlide(); };
    s.timer = setTimeout(finishSlide, TURN_MS + 100);
    strip.addEventListener("transitionend", s.onEnd);
    strip.style.transition = `transform ${TURN_MS}ms cubic-bezier(.22, .61, .36, 1)`;
    strip.style.transform = `translateX(${-d * PG.w}px)`;
  });
}
/** Show page p of this chapter: at once, or (one page away) with a slide. */
function setPage(p, slideThere = false) {
  const from = S.page;
  S.page = Math.max(0, Math.min(S.pages - 1, p));
  if (slideThere && Math.abs(S.page - from) === 1 && !touching && !scrolling && PG.w > 1) { slideBy(S.page - from); return; }
  finishSlide();
  jump(leftPages() + S.page);
}
/** A page of this chapter was turned by the reader. */
function afterTurn() {
  updatePage(); onUserMovedText();
  S.anchor = topVisibleWord();
  trailAt(S.anchor);
}
track.addEventListener("touchstart", () => { finishSlide(); touching = true; lastTouchAt = Date.now(); }, { passive: true });
function touchOver() {
  touching = false; lastTouchAt = Date.now();
  if (!scrolling && pendingArrange) { pendingArrange = false; arrange(); } // a touch that scrolled nothing
}
track.addEventListener("touchend", touchOver, { passive: true });
track.addEventListener("touchcancel", touchOver, { passive: true });
let endTimer = 0;
track.addEventListener("scroll", () => {
  if (slide) return; // a tap's slide moves the strip, not the scroll position
  // a correction made from script lands exactly on the current page: nothing is moving
  if (!scrolling && !touching && Math.abs(track.scrollLeft - (pad + leftPages() + S.page) * PG.w) < 1) return;
  if (!scrolling) {
    scrolling = true;
    if (touching) { swipeBegan = performance.now(); if (S.chrome) setChrome(false); }
  }
  if (touching) byFinger = true;
  // "scrollend" says when it is over; the timer is for a WebView without it, and a safety net
  clearTimeout(endTimer); endTimer = setTimeout(scrollEnded, HAS_SCROLLEND ? 400 : 160);
  if (!S.book || S.noText || S.ch < 0) return;
  let idx = indexNow();
  if (idx === shownIdx) return;
  // Swiped on into the chapter before or after: it becomes the current one now, not when the
  // page comes to rest, so that the chapter beyond it is ready before the swiping gets there.
  // (Not on its very first page, unless it has no other: a finger wavering at the join would
  // swap them back and forth.)
  const lp = leftPages(), into = idx - lp - S.pages, back = lp - 1 - idx;
  if (into >= 0 && into < rightPages() && into >= Math.min(1, NEXT.pages - 1)) crossInto(NEXT, into, true, true);
  else if (idx >= 0 && back >= 0 && back >= Math.min(1, PREV.pages - 1)) crossInto(PREV, idx, true, true);
  shownIdx = idx = indexNow();
  const [ch, page] = posAt(Math.max(0, Math.min(leftPages() + S.pages + rightPages() - 1, idx)));
  updatePage(ch, page); // the number under the page keeps up
}, { passive: true });
if (HAS_SCROLLEND) track.addEventListener("scrollend", scrollEnded);
/** Whatever page of the strip is on screen now becomes the state: a page of this chapter, or a
 * neighbour chapter (which then becomes the current one). */
function landed(byUser) {
  if (!S.book || S.noText || S.ch < 0) return;
  const lp = leftPages(), last = lp + S.pages + rightPages() - 1;
  let idx = indexNow();
  if (idx < 0 || idx > last) { idx = Math.max(0, Math.min(last, idx)); jump(idx); } // at rest on the empty room
  const crossed = crossedMoving; crossedMoving = false;
  if (idx < lp) crossInto(PREV, idx, byUser);
  else if (idx >= lp + S.pages) crossInto(NEXT, idx - lp - S.pages, byUser);
  else if (idx - lp !== S.page || crossed) { S.page = idx - lp; if (byUser) afterTurn(); else updatePage(); }
  else updatePage();
}
/** The track has come to rest: a swipe has snapped to its page. */
function scrollEnded() {
  clearTimeout(endTimer);
  if (touching) { endTimer = setTimeout(scrollEnded, 200); return; } // finger resting mid-drag
  if (!scrolling || slide) return;
  scrolling = false; lastTouchAt = Date.now();
  const user = byFinger; byFinger = false;
  landed(true);
  if (pendingArrange && !slide) { pendingArrange = false; arrange(); }
  if (user && S.book) { swipedAt = Date.now(); diagShow("swipe", performance.now() - swipeBegan); }
}
/** Forward or back one page (taps, volume buttons, keys), into the next or previous chapter at the ends. */
let turning = Promise.resolve();
function turnPage(dir) { turning = turning.then(() => doTurn(dir)).catch(() => {}); return turning; }
async function doTurn(dir) {
  if (!S.book || S.noText || S.ch < 0) return;
  const p = S.page + dir;
  lastTouchAt = Date.now();
  if (p >= 0 && p < S.pages) { setPage(p, true); afterTurn(); return; }
  if (!canTurn(dir)) { if (dir > 0) toast("That is the end of the book."); return; }
  if (dir > 0 ? rightPages() : leftPages()) {
    // the neighbour chapter is in the strip: slide onto it, then the two swap roles
    if (scrolling || touching) jump(indexNow() + dir); else await slideBy(dir);
    landed(true);
    return;
  }
  await loadChapter(S.ch + dir); // not laid out yet: go straight there
  if (dir < 0) setPage(S.pages - 1);
  S.anchor = topVisibleWord(); updatePage(); onUserMovedText();
  trailAt(S.anchor);
}
/** Text size, screen size or the bars changed: lay the chapters out again and stay on the same word. */
let relayoutTimer = 0;
function relayout() {
  if (!S.book || S.noText || !visible("reader")) return;
  setGeometry(); pgSync();
  if (S.ch < 0) { arrange(); return; }
  for (const k of [PREV, NEXT]) if (k.ch >= 0 && k.pane.style.display !== "none") k.pages = columnsIn(k.el);
  layoutPages();
  S.page = Math.max(0, Math.min(S.pages - 1, pageOfSpan(S.spans[S.anchor - S.chStart])));
  arrange();
  updatePage();
}
let relayoutForce = false;
function relayoutSoon(force) {
  if (force === true) relayoutForce = true;
  clearTimeout(relayoutTimer);
  relayoutTimer = setTimeout(() => {
    if (!S.book || !visible("reader") || SHEETS.some(visible)) return; // behind a sheet: done when it closes
    const r = scroller.getBoundingClientRect();
    if (relayoutForce || Math.abs(r.width - PG.w) > 0.5 || Math.abs(r.height - PG.h) > 0.5 || pgKey() !== PG.key) relayout();
    relayoutForce = false;
  }, 120);
}
window.addEventListener("resize", () => relayoutSoon());
strip.addEventListener("load", (e) => { if (e.target.tagName === "IMG") relayoutSoon(true); }, true); // a late picture moved the text

function pgKey() {
  const b = S.book;
  return [b.word_count, b.chapters.length, prefs.font, Math.round(PG.w), Math.round(PG.h), INSETS.top].join("|");
}
function pgCount(n) {
  const c = S.book.chapters[n];
  return PG.counts[n] || Math.max(1, Math.ceil((c.end - c.start) / PG.wpp));
}
function pgRebuild() {
  const chs = S.book.chapters;
  let words = 0, pages = 0, exact = true;
  chs.forEach((c, i) => {
    const k = PG.counts[i];
    if (!k) exact = false; else if (k > 1) { words += c.end - c.start; pages += k - 0.5; }
  });
  PG.wpp = pages ? Math.max(30, words / pages) : WPP;
  PG.base = [0];
  for (let i = 0; i < chs.length; i++) PG.base.push(PG.base[i] + pgCount(i));
  PG.total = Math.max(1, PG.base[chs.length]); PG.exact = exact;
}
/** Start (or reuse) the page counts for this book at this text and screen size. */
function pgSync() {
  if (!S.book || S.noText) return;
  const key = pgKey();
  if (PG.book === S.book.id && PG.key === key) return;
  PG.book = S.book.id; PG.key = key;
  PG.counts = new Array(S.book.chapters.length).fill(0);
  try {
    const saved = JSON.parse(localStorage.getItem("booksync-pages-" + S.book.id));
    if (saved && saved.key === key && saved.counts.length === PG.counts.length) PG.counts = saved.counts;
  } catch (e) {}
  pgRebuild(); pgMeasure();
}
/** Resolves once the page has been left alone for a moment: laying out a whole chapter in the
 * background takes long enough to make a page turn stutter. */
let lastTouchAt = 0;
function quiet() {
  return new Promise((res) => {
    (function wait() {
      if (Date.now() - lastTouchAt < 2000 || scrolling || touching) setTimeout(wait, 400); else setTimeout(res, 30);
    })();
  });
}
/** Background pass: lay out each chapter not counted yet, a little at a time. */
async function pgMeasure() {
  const run = ++PG.run, book = S.book, chs = book.chapters;
  const stale = () => run !== PG.run || S.book !== book;
  let done = 0;
  for (let n = 0; n < chs.length; n++) {
    if (PG.counts[n]) continue;
    await quiet();
    if (stale()) return;
    if (n === S.ch) { PG.counts[n] = S.pages; continue; }
    const html = await chapterHtml(n).catch(() => null);
    if (stale()) return;
    if (html == null) continue;
    measEl.innerHTML = html;
    await picturesIn(measEl, 1500);
    if (stale()) return;
    if (!PG.counts[n]) PG.counts[n] = columnsIn(measEl);
    if (++done % 6 === 0) { pgRebuild(); updatePage(); pgSave(); }
  }
  measEl.innerHTML = "";
  pgRebuild(); updatePage(); pgSave();
}
/** Page number of any word in the book: exact in the chapter on screen, by proportion elsewhere. */
function pageOf(word) {
  const chs = S.book.chapters;
  if (!chs.length) return 1;
  const n = chapterOf(word), c = chs[n];
  if (n === S.ch) { const el = S.spans[word - S.chStart]; if (el) return PG.base[n] + pageOfSpan(el) + 1; }
  const k = pgCount(n);
  return PG.base[n] + Math.min(k - 1, Math.floor(((word - c.start) / Math.max(1, c.end - c.start)) * k)) + 1;
}
async function gotoPageNumber(num) {
  if (S.noText) return;
  num = Math.max(1, Math.min(PG.total, Math.round(num) || 1));
  let n = 0;
  while (n + 1 < S.book.chapters.length && PG.base[n + 1] < num) n++;
  await loadChapter(n);
  setPage(num - PG.base[n] - 1);
  S.anchor = topVisibleWord();
  updatePage();
  trailAt(S.anchor);
}

function updatePage(ch = S.ch, page = S.page) {
  if (!S.book || S.ch < 0 || ch < 0 || ch >= S.book.chapters.length) return;
  const inChapter = ch === S.ch ? S.pages : pgCount(ch);
  const cur = PG.base[ch] + page + 1, total = Math.max(cur, PG.total), left = inChapter - 1 - page;
  const of = `${cur} of ${PG.exact ? "" : "~"}${total}`;
  $("#st-page").textContent = of;
  $("#bookbar i").style.width = (cur / total) * 100 + "%";
  if (!S.chrome) return;
  $("#r-page").textContent = `${of} · ${Math.round((cur / total) * 100)}% · ` +
    (left ? `${left} page${left > 1 ? "s" : ""} left in chapter` : "last page of chapter");
  const scrub = $("#page-scrub");
  if (!S.pageScrubbing) { scrub.max = String(total); scrub.value = String(cur); }
}
$("#page-scrub").addEventListener("input", (e) => {
  S.pageScrubbing = true;
  $("#r-page").textContent = `${e.target.value} of ${PG.exact ? "" : "~"}${PG.total}`;
});
$("#page-scrub").addEventListener("change", async (e) => {
  S.pageScrubbing = false;
  await gotoPageNumber(+e.target.value);
  onUserMovedText();
});

const ICON = {
  battery: '<svg viewBox="0 0 24 24"><rect x="7" y="5" width="10" height="16" rx="1.5"/><path d="M10 2.5h4"/></svg>',
  clock: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>',
};
/** Battery and time under the page: Android's own status bar is hidden while reading. */
function updateStatusLine() {
  if (!S.book) return;
  let level = -1;
  try { level = Native.battery(); } catch (e) {}
  $("#st-battery").innerHTML = level >= 0 ? `${ICON.battery}${level} %` : "";
  $("#st-clock").innerHTML = new Date().toLocaleTimeString([], { hour: "numeric", minute: "2-digit" }) + ICON.clock;
}
setInterval(updateStatusLine, 20000);

// ---------------------------------------------------------------- sync maths
function wordAtTime(t) {
  const a = S.tArr; if (!a) return -1;
  if (t < a[S.first] - 0.05) return -1;
  let lo = S.first, hi = S.last;
  while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (a[mid] <= t) lo = mid; else hi = mid - 1; }
  return lo;
}
function timeOfWord(w) {
  if (!S.tArr || w > S.last) return null;
  if (w < S.first) return 0;
  for (let i = w; i <= S.last; i++) if (S.times[i] != null) return S.times[i];
  return null;
}
function notSyncedMsg() {
  if (!S.book.tracks.length) return "This book has no audiobook yet. Add one from Details › Add files from this phone.";
  return S.tArr ? `This part isn't synced yet (the PC had transcribed ${Math.round((S.book.progress || 0) * 100)}%). Tap "Update sync" in the library later.`
                : "No sync data yet: the PC is still transcribing. Tap \"Update sync\" in the library later.";
}

// ---------------------------------------------------------------- chapters (audio)
/** Where each chapter of the text starts in the audio (same rule the car's chapter list uses). */
function buildAudioChapters() {
  const b = S.book, out = [];
  if (S.tArr) {
    for (let i = 0; i < b.chapters.length; i++) {
      const t = timeOfWord(b.chapters[i].start);
      if (t == null || t >= b.duration - 1) break;
      const last = out[out.length - 1];
      if (last && t <= last.t0 + 1) { last.idx = i; last.title = b.chapters[i].title; }
      else out.push({ idx: i, title: b.chapters[i].title, t0: t });
    }
  }
  if (!out.length) {
    let o = 0;
    b.tracks.forEach((t, k) => { out.push({ idx: -1, title: t.spoken || t.title_tag || t.name || `Part ${k + 1}`, t0: o }); o += t.duration; });
  } else if (out[0].t0 > 1) out.unshift({ idx: -1, title: b.title, t0: 0 });
  else out[0].t0 = 0;
  out.forEach((c, i) => { c.t1 = i + 1 < out.length ? out[i + 1].t0 : b.duration; });
  S.audioChapters = out;
}
function audioChapterAt(t) {
  const a = S.audioChapters; let i = 0;
  while (i + 1 < a.length && a[i + 1].t0 <= t + 0.001) i++;
  return i;
}

// ---------------------------------------------------------------- playback
function togglePlay() {
  if (!S.book) return;
  if (P.playing()) { P.pause(); savePosition(true, "audio"); updatePills(); return; }
  if (S.textMoved) {
    // You read on from where the narrator was. Start the narrator at this page when the sync
    // data can say where that is; otherwise just carry on from where the audio stopped.
    if (timeOfWord(topVisibleWord()) != null) listenFromHere(false);
    else if (S.book.audio_ready && !S.toldUnsynced) {
      S.toldUnsynced = true;
      toast((S.tArr ? "This part of the book isn't synced with the audio yet" : "This book isn't synced with its audio yet") +
        ", so the narrator carries on from where it last stopped.", 7000);
    }
  }
  setFollowing(true);
  P.play();
  updatePills();
}
/** The narrator was started at this word, a moment before it is spoken. Until it gets there the
 * page stays put: the words just before it may be on the previous page. */
function holdPage(word) { S.hold = { word, until: Date.now() + 8000 }; }
function listenFromHere(play = true) {
  const top = topVisibleWord(), t = timeOfWord(top);
  if (t == null) { toast(notSyncedMsg(), 5000); return false; }
  if (P.seek(Math.max(0, t - 0.1)) === false) return false;
  holdPage(top);
  S.textMoved = false;
  setFollowing(true);
  if (play) P.play();
  updatePills();
  return true;
}
async function goToAudio(quiet = false) {
  const w = wordAtTime(P.time());
  setFollowing(true); S.textMoved = false; S.hold = null;
  if (w >= 0) { await showWord(w, false, true); setNowWord(w, true); }
  else if (!quiet) toast(S.tArr ? "The narrator is before the start of the text (intro)." : notSyncedMsg());
  updatePills();
}
/* The skip buttons, chapter buttons and scrubbers. You moved the narrator, so the audio leads:
 * the page goes to it, and Play carries on from there rather than from the page you were on. */
function seekBy(delta) { if (P.seek(P.time() + delta) !== false) afterSeek(); }
function seekTo(t) { if (P.seek(t) !== false) afterSeek(); }
let seekTimer = 0;
function afterSeek() {
  S.textMoved = false; S.following = true; S.hold = null;
  updateAudioUI(true); updatePills();
  clearTimeout(seekTimer);
  seekTimer = setTimeout(async () => { if (S.book) { await goToAudio(true); if (S.book) offerNarratorPlace(); } }, 250);
}
function prevChapter() {
  const t = P.time(), i = audioChapterAt(t), c = S.audioChapters[i];
  if (!c) return;
  seekTo(t - c.t0 > 3 || i === 0 ? c.t0 : S.audioChapters[i - 1].t0);
}
function nextChapter() {
  const i = audioChapterAt(P.time());
  if (i + 1 < S.audioChapters.length) seekTo(S.audioChapters[i + 1].t0); else toast("This is the last chapter.");
}
function setFollowing(on) { S.following = on; updatePills(); }
/** Is the word the narrator is speaking on the page being shown? */
function wordOnPage(w) {
  const span = w >= 0 ? S.spans[w - S.chStart] : null; // none when it is in another chapter
  return !!span && pageOfSpan(span) === S.page;
}
function narratorOnPage() { return !S.noText && P.mine() && wordOnPage(wordAtTime(P.time())); }
/* You turned away from the narrator while it plays. The way back shows on the page itself for a
 * while (afterwards it is still in the controls), since the controls are usually hidden. */
const REJOIN_MS = 12000;
let rejoinTimer = 0;
function offerRejoin() {
  S.rejoinUntil = Date.now() + REJOIN_MS;
  clearTimeout(rejoinTimer);
  rejoinTimer = setTimeout(syncRejoin, REJOIN_MS + 50);
  syncRejoin();
}
function syncRejoin() {
  const show = !!S.book && !!S.tArr && !S.following && !S.chrome && P.playing() && Date.now() < (S.rejoinUntil || 0);
  $("#rejoin").classList.toggle("hidden", !show);
}
let pillState = "";
function updatePills() {
  if (!S.book) return;
  syncRejoin();
  const playing = P.playing();
  const state = [S.book.id, playing, !!S.tArr, S.following, S.textMoved, busy(), S.back ? S.back.at : 0].join();
  if (state === pillState) return;
  pillState = state;
  const icon = playing ? "&#10074;&#10074;" : "&#9654;";
  $("#play").innerHTML = icon; $("#now-play").innerHTML = icon;
  $("#go-audio").classList.toggle("hidden", !(S.tArr && !S.following && playing));
  $("#listen-here").classList.toggle("hidden", !(S.tArr && (playing ? !S.following : S.textMoved)));
  $("#go-back").classList.toggle("hidden", !S.back);
  if (S.back) $("#go-back").textContent = "\u21A9 Back to " + placeName(S.back);
  syncScreenOn();
}

// ---------------------------------------------------------------- places
/* "Where was I?" Reading on, page after page, leaves no trace. But when the page then jumps a
 * long way (the slider under the page caught by a thumb, the contents list, a search result, the
 * page being taken to the narrator), the place it left is kept, and one tap goes back to it.
 * The player does the same for the narrator (it sees every way the narrator can be moved: this
 * screen, the notification, the car), and keeps where each spell of listening began. All of
 * them are listed under Contents > Places. See BookStore.addPlace. */
const BACK_MS = 10 * 60000; // how long the way back is offered above the controls
const trail = { word: -1, steps: 0, since: 0, byNarrator: false };
/** The page has come to rest on this word: by the reader's hand, or (byNarrator) following the audio. */
function trailAt(word, byNarrator = false) {
  if (!S.book || S.noText || word < 0) return;
  const far = Math.max(200, PG.wpp * 3); // three pages or less is reading on; more is a jump
  if (trail.word >= 0 && Math.abs(word - trail.word) > far) {
    // Worth keeping if it was a place being read, not a stop on the way somewhere: the reader got
    // there page by page, or stayed a while. The narrator's own places are the player's to keep:
    // not when it was the narrator that jumped, nor when it plays on where the page left it.
    const read = trail.steps >= 2 || Date.now() - trail.since > 30000;
    if (read && !(trail.byNarrator && (byNarrator || P.playing()))) rememberPage(trail.word);
    trail.steps = 0; trail.since = Date.now();
  } else if (word !== trail.word) trail.steps++;
  trail.word = word; trail.byNarrator = byNarrator;
}
function rememberPage(word) {
  const t = timeOfWord(word), place = { word, time: t == null ? -1 : t, kind: "page", at: Date.now() / 1000 };
  try { Native.addPlace(S.book.id, place.word, place.time, place.kind); } catch (e) { return; }
  offerBack(place);
}
function offerBack(place) {
  S.back = place; updatePills();
  if (!S.chrome) toast(`Kept your place: ${placeName(place)}. Tap the middle of the page for the way back.`, 6000);
}
/** The narrator's places are kept by the player: offer the newest if it was kept just now. */
function offerNarratorPlace() {
  let list = []; try { list = JSON.parse(Native.places(S.book.id)); } catch (e) {}
  const p = list[list.length - 1];
  if (p && p.kind === "audio" && Date.now() / 1000 - p.at < 5 && (!S.back || S.back.at < p.at)) offerBack(p);
}
/** The word a kept place is at, or -1 when only its audio time is known and the book isn't synced there. */
function placeWord(p) {
  if (S.noText) return -1;
  return p.word >= 0 ? Math.min(p.word, S.book.word_count - 1) : p.time >= 0 && S.tArr ? wordAtTime(p.time) : -1;
}
function placeName(p) { const w = placeWord(p); return w >= 0 ? "page " + pageOf(w) : fmt(p.time) + " in the audio"; }
function goToPlace(p) {
  closeSheets();
  if (p.kind === "page" && p.word >= 0) gotoWord(p.word); // the page only: the narrator was not there
  else if (p.time >= 0) seekTo(p.time);                   // the narrator, and the page follows it
}
$("#go-back").onclick = () => { const p = S.back; S.back = null; updatePills(); if (p) goToPlace(p); };
const PLACE_WHY = { page: "You were reading here before the page jumped away", audio: "The narrator was here before it was moved", start: "You started listening here" };
function ago(at) {
  const s = Date.now() / 1000 - at, d = new Date(at * 1000);
  if (s < 90) return "just now";
  if (s < 3600) return Math.round(s / 60) + " minutes ago";
  const time = d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
  if (new Date().toDateString() === d.toDateString()) return "today, " + time;
  return d.toLocaleDateString([], { weekday: "short", day: "numeric", month: "short" }) + ", " + time;
}
function renderPlaces() {
  let list = []; try { list = JSON.parse(Native.places(S.book.id)); } catch (e) {}
  S.places = list.reverse(); // the latest first
  $("#pl-list").innerHTML = S.places.length ? S.places.map((p, i) => {
    const w = placeWord(p);
    const where = [w >= 0 ? "Page " + pageOf(w) : "", p.kind !== "page" && p.time >= 0 ? fmt(p.time) + " into the audio" : ""].filter(Boolean).join(" \u00B7 ");
    const chapter = w >= 0 ? S.book.chapters[chapterOf(w)].title : (S.audioChapters[audioChapterAt(p.time)] || {}).title || "";
    return `<div class="item" data-i="${i}"><span class="t">${esc(where)}<small>${esc(chapter)}</small><small>${PLACE_WHY[p.kind] || ""} \u00B7 ${ago(p.at)}</small></span>
      <button class="x" title="Forget this place">&#10005;</button></div>`;
  }).join("")
    : `<div class="empty">No places kept yet.<br><br>When the page jumps a long way from where you were reading (the slider under the page, the contents list, a search), the place you left is kept here, and so is the narrator's place when it is moved. One tap goes back.<br><br>The place each spell of listening began is kept here too.</div>`;
}
$("#pl-list").onclick = (e) => {
  const it = e.target.closest(".item"); if (!it) return;
  const p = S.places[+it.dataset.i];
  if (e.target.closest(".x")) {
    Native.removePlace(S.book.id, p.at);
    if (S.back && Math.abs(S.back.at - p.at) < 1) { S.back = null; updatePills(); }
    renderPlaces();
    return;
  }
  setChrome(false); goToPlace(p);
};

// ---------------------------------------------------------------- the loop
/* Housekeeping: where the narrator is, the highlight, the player's labels. It wakes when there
 * is something to do: while the narrator plays, at the moment it reaches the next word (about
 * three times a second, and the highlight then moves exactly on the word); otherwise once a
 * second. The player reports its own changes (onNative "player"), so nothing has to be asked
 * for in between. */
/** Milliseconds until the narrator starts the next word. */
function untilNextWord(t) {
  const a = S.tArr;
  if (!a || !P.mine()) return 1000; // not synced: only the labels to keep up
  if (!P.s.playing) return 250;     // starting up, or waiting for the file
  const end = Math.min(a.length - 1, S.last);
  let j = Math.max(S.nowWord + 1, S.first);
  while (j <= end && a[j] <= t) j++;
  if (j > end) return 1000;
  return Math.max(40, Math.min(1000, ((a[j] - t) / (P.s.speed || 1)) * 1000 + 8));
}
let lastPoll = 0, lastUi = 0, wasPlaying = false, tickTimer = 0;
function tick() {
  clearTimeout(tickTimer);
  if (!S.book) return;
  const now = performance.now();
  if (now - lastPoll > 900 && !scrolling) { lastPoll = now; P.poll(); }
  const playing = P.playing();
  if (playing !== wasPlaying) { wasPlaying = playing; updatePills(); } // paused from notification/car/headset
  const t = P.time();
  if (S.textMoved && P.mine() && (P.s.pstate === undefined || P.s.pstate >= 3)) {
    // "Play starts at the page I read to" only holds while the narrator stays where it was.
    if (S.movedFrom == null) S.movedFrom = t;
    else if (Math.abs(t - S.movedFrom) > 3) {
      S.textMoved = false; S.following = true;
      if (!P.playing()) goToAudio(true);
      updatePills();
    }
  }
  if (now - lastUi > 900) { lastUi = now; updateAudioUI(false, t); }
  if (P.mine()) {
    const w = wordAtTime(t);
    if (w !== S.nowWord) setNowWord(w);
  }
  if (S.found && Date.now() > S.found.until) { S.found = null; paintFound(); }
  if (S.back && Date.now() - S.back.at * 1000 > BACK_MS) { S.back = null; updatePills(); }
  syncScreenOn();
  // not at all while the app is in the background
  if (!document.hidden) tickTimer = setTimeout(tick, playing ? untilNextWord(t) : 1000);
}
document.addEventListener("visibilitychange", () => { if (!document.hidden && S.book) tick(); });
async function setNowWord(w, force = false) {
  const old = S.spans[S.nowWord - S.chStart];
  if (old) old.classList.remove("now");
  S.nowWord = w;
  if (w < 0) return;
  // The narrator has reached the page you turned to: from here the page follows it again.
  if (!S.following && !S.textMoved && !force && !scrolling && !touching && !slide && P.playing() && wordOnPage(w)) {
    setFollowing(true);
  }
  let follow = S.following && !S.textMoved && P.playing();
  const h = S.hold;
  if (h && !force) {
    if (w >= h.word || Date.now() > h.until) S.hold = null; // the narrator reached the word it was started at
    else follow = false;
  }
  if ((follow || force) && chapterOf(w) !== S.ch) { await loadChapter(chapterOf(w)); updatePage(); }
  const span = S.spans[w - S.chStart];
  if (!span) return;
  span.classList.add("now");
  if (follow || force) { // the narrator reached the next page: turn it
    const p = pageOfSpan(span);
    if (p !== S.page) { S.anchor = w; setPage(p, !force); updatePage(); trailAt(w, true); }
  }
}

/** Mini player line + the Now playing sheet: chapter, time left in chapter and in the book. */
/** Milliseconds of listening left on the sleep timer (the player counts them; 0 = off). */
function sleepLeft() {
  const s = P.s;
  if (!s.sleep) return 0;
  return Math.max(1, s.sleep - (s.playing ? Date.now() - s.at : 0));
}
function syncSleep() {
  const left = sleepLeft(), mins = left ? Math.max(1, Math.ceil(left / 60000)) : 0;
  for (const el of document.querySelectorAll(".sleep")) {
    el.classList.toggle("on", !!left);
    el.querySelector("small").textContent = left ? mins + " min" : "";
    const sel = el.querySelector("select");
    const off = left ? `Turn off (${mins} min left)` : "Sleep timer off";
    if (sel.options[1].textContent !== off) sel.options[1].textContent = off;
    if (sel.value !== "") sel.value = ""; // nothing ticked, so picking the same length again starts it afresh
  }
}
document.querySelectorAll(".sleep select").forEach((sel) => (sel.onchange = () => {
  const mins = +sel.value;
  P.s.sleep = mins * 60000; // shown at once; the player's own count follows
  Native.setSleep(mins);
  syncSleep();
  toast(mins ? `The narrator will pause after ${mins} minutes of listening.` : "Sleep timer off.", 4000);
}));

function updateAudioUI(force, t = P.time()) {
  const b = S.book; if (!b) return;
  if (!force && !S.chrome && !visible("now")) return; // none of it is on screen
  syncSleep();
  const speed = P.mine() ? (P.s.speed || 1) : prefs.speed;
  const i = audioChapterAt(t), c = S.audioChapters[i] || { title: b.title, t0: 0, t1: b.duration };
  const chLeft = Math.max(0, c.t1 - t) / speed, bookLeft = Math.max(0, b.duration - t) / speed;
  $("#mini-chapter").textContent = c.title;
  $("#mini-left").textContent = b.audio_ready ? `${fmt(chLeft)} left in chapter · ${fmt(bookLeft)} left in book`
    : b.tracks.length ? "Audio isn't on this phone yet" : "No audiobook yet";
  if (!visible("now") && !force) return;
  $("#now-title").textContent = b.title;
  $("#now-author").textContent = b.author ? "by " + b.author : "";
  $("#now-narrator").textContent = b.narrator ? "Narrated by " + b.narrator : "";
  const cover = $("#now-cover");
  cover.classList.toggle("has", !!b.cover);
  cover.style.backgroundImage = b.cover ? `url('${coverUrl(b)}')` : "";
  cover.textContent = b.cover ? "" : b.title;
  $("#now-chapter-n").textContent = `Chapter ${i + 1} of ${S.audioChapters.length}`;
  $("#now-chapter-title").textContent = c.title;
  $("#ch-elapsed").textContent = fmt(t - c.t0);
  $("#ch-left").textContent = `${fmt(chLeft)} left in chapter`;
  if (!S.chScrubbing) $("#ch-scrub").value = String(Math.round(((t - c.t0) / Math.max(1, c.t1 - c.t0)) * 1000));
  if (!S.scrubbing) {
    $("#scrub").value = String(Math.round((t / (b.duration || 1)) * 1000));
    $("#time").textContent = `${fmt(t)} of ${fmt(b.duration)} · ${Math.round((t / (b.duration || 1)) * 100)}%`;
  }
  $("#book-left").textContent = `${fmt(bookLeft)} left in book`;
  $("#speed-note").textContent = speed !== 1 ? `Times left are at ${speed}× speed` : "";
}

// ---------------------------------------------------------------- highlights
function paintHighlights() {
  const end = S.book.chapters[S.ch].end;
  for (const el of textEl.querySelectorAll("w.mark")) el.classList.remove("mark", "mark-end");
  for (const h of S.highlights) {
    if (h.end < S.chStart || h.start >= end) continue;
    for (let w = Math.max(h.start, S.chStart); w <= Math.min(h.end, end - 1); w++) {
      const el = S.spans[w - S.chStart];
      if (el) { el.classList.add("mark"); if (w === h.end) el.classList.add("mark-end"); }
    }
  }
}
function paintFound() {
  for (const el of textEl.querySelectorAll("w.found")) el.classList.remove("found");
  const f = S.found; if (!f) return;
  for (let w = f.start; w < f.start + f.len; w++) S.spans[w - S.chStart]?.classList.add("found");
}
/** Words covered by the current text selection, as [first, last] book word indexes, or null. */
function selectedWords() {
  const sel = getSelection();
  if (!sel.rangeCount || sel.isCollapsed || !textEl.contains(sel.anchorNode)) return null;
  const r = sel.getRangeAt(0), spans = S.spans;
  const cmp = (i) => { const n = spans[i].firstChild; return n ? r.comparePoint(n, Math.min(1, n.length || 0)) : -1; };
  let lo = 0, hi = spans.length;
  while (lo < hi) { const mid = (lo + hi) >> 1; if (cmp(mid) >= 0) hi = mid; else lo = mid + 1; }
  const a = lo;
  lo = a - 1; hi = spans.length - 1;
  while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (cmp(mid) <= 0) lo = mid; else hi = mid - 1; }
  const b = lo;
  return a < spans.length && b >= a ? [S.chStart + a, S.chStart + b] : null;
}
document.addEventListener("selectionchange", () => {
  if (!S.book) return;
  $("#add-highlight").classList.toggle("hidden", !selectedWords());
});
$("#add-highlight").onclick = () => {
  const range = selectedWords(); if (!range) return;
  const [start, end] = range;
  let text = "";
  for (let w = start; w <= end && text.length < 220; w++) text += (text ? " " : "") + S.spans[w - S.chStart].textContent;
  S.highlights = S.highlights.filter((h) => h.end < start || h.start > end); // replace anything it overlaps
  S.highlights.push({ id: Date.now().toString(36), start, end, text, at: Date.now() });
  S.highlights.sort((x, y) => x.start - y.start);
  Native.saveHighlights(S.book.id, JSON.stringify(S.highlights));
  getSelection().removeAllRanges();
  $("#add-highlight").classList.add("hidden");
  paintHighlights();
  toast("Highlighted. Find it under Contents › Highlights.");
};

// ---------------------------------------------------------------- contents + highlights sheet
$("#open-contents").onclick = () => { showTab("toc"); openSheet("contents"); };
$("#tab-toc").onclick = () => showTab("toc");
$("#tab-hl").onclick = () => showTab("hl");
$("#tab-pl").onclick = () => showTab("pl");
function showTab(which) {
  for (const k of ["toc", "hl", "pl"]) {
    $("#tab-" + k).classList.toggle("on", which === k); $("#" + k + "-list").classList.toggle("hidden", which !== k);
  }
  if (which === "toc") {
    const here = topVisibleWord(), toc = S.book.toc;
    let cur = 0; toc.forEach((e, i) => { if (e.word <= here) cur = i; });
    $("#toc-list").innerHTML = toc.map((e, i) =>
      `<button class="item l${e.level} ${i === cur ? "cur" : ""}" data-word="${e.word}"><span class="t">${esc(e.title)}</span><span class="n">p. ${pageOf(e.word)}</span></button>`).join("");
    if (!toc.length) $("#toc-list").innerHTML = `<div class="empty">No text yet, so there is no contents list.</div>`;
    $("#toc-list .cur")?.scrollIntoView({ block: "center" });
  } else if (which === "hl") {
    $("#hl-list").innerHTML = S.highlights.length ? S.highlights.map((h) =>
      `<div class="item" data-word="${h.start}" data-len="${h.end - h.start + 1}" data-id="${h.id}">
         <span class="t">${esc(h.text)}${h.text.length >= 220 ? "…" : ""}<small>${esc(S.book.chapters[chapterOf(h.start)].title)} · p. ${pageOf(h.start)}</small></span>
         <button class="x" title="Remove highlight">&#10005;</button></div>`).join("")
      : `<div class="empty">No highlights yet.<br><br>Press and hold on the text to select a passage, then tap <b>Highlight</b>.</div>`;
  } else renderPlaces();
}
$("#toc-list").onclick = (e) => {
  const it = e.target.closest(".item"); if (!it) return;
  closeSheets(); setChrome(false); gotoWord(+it.dataset.word);
};
$("#hl-list").onclick = (e) => {
  const it = e.target.closest(".item"); if (!it) return;
  if (e.target.closest(".x")) {
    S.highlights = S.highlights.filter((h) => h.id !== it.dataset.id);
    Native.saveHighlights(S.book.id, JSON.stringify(S.highlights));
    paintHighlights(); showTab("hl");
    return;
  }
  closeSheets(); setChrome(false); gotoWord(+it.dataset.word, { flash: Math.min(+it.dataset.len, 400) });
};

// ---------------------------------------------------------------- search (find in book)
$("#open-search").onclick = () => {
  if (S.noText) { toast("There is no text to search yet."); return; }
  openSheet("search"); $("#search-input").focus();
};
$("#search-form").onsubmit = (e) => { e.preventDefault(); $("#search-input").blur(); runSearch($("#search-input").value); };
async function chapterWords(n) {
  if (S.wordsCache[n]) return S.wordsCache[n];
  const html = await fetch(`/books/${S.book.id}/chapters/${String(n).padStart(4, "0")}.html`).then((r) => r.text());
  const doc = new DOMParser().parseFromString(html, "text/html");
  return (S.wordsCache[n] = Array.from(doc.getElementsByTagName("w"), (w) => w.textContent));
}
async function runSearch(query) {
  const run = ++S.searchRun, needle = query.trim().toLowerCase().replace(/\s+/g, " ");
  const list = $("#search-list"), status = $("#search-status");
  list.innerHTML = "";
  if (needle.length < 2) { status.textContent = "Type at least 2 letters."; return; }
  const book = S.book, results = [];
  for (let n = 0; n < book.chapters.length && results.length < 300; n++) {
    const words = await chapterWords(n);
    if (run !== S.searchRun || S.book !== book) return;
    const starts = new Array(words.length);
    let text = "";
    for (let i = 0; i < words.length; i++) { starts[i] = text.length; text += words[i].toLowerCase() + " "; }
    let from = 0, p;
    while ((p = text.indexOf(needle, from)) >= 0 && results.length < 300) {
      let lo = 0, hi = starts.length - 1;
      while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (starts[mid] <= p) lo = mid; else hi = mid - 1; }
      let last = lo; while (last + 1 < starts.length && starts[last + 1] < p + needle.length) last++;
      results.push({ n, word: book.chapters[n].start + lo, len: last - lo + 1,
        before: words.slice(Math.max(0, lo - 6), lo).join(" "), hit: words.slice(lo, last + 1).join(" "),
        after: words.slice(last + 1, last + 9).join(" ") });
      from = p + needle.length;
    }
    if (n % 10 === 0) status.textContent = `Searching… ${Math.round((n / book.chapters.length) * 100)}%`;
  }
  status.textContent = results.length ? `${results.length}${results.length >= 300 ? "+" : ""} result(s) for "${query.trim()}"` : `Nothing found for "${query.trim()}".`;
  list.innerHTML = results.map((r) =>
    `<button class="item" data-word="${r.word}" data-len="${r.len}"><span class="t">…${esc(r.before)} <b>${esc(r.hit)}</b> ${esc(r.after)}…<small>${esc(book.chapters[r.n].title)} · p. ${pageOf(r.word)}</small></span></button>`).join("");
}
$("#search-list").onclick = (e) => {
  const it = e.target.closest(".item"); if (!it) return;
  closeSheets(); setChrome(false); gotoWord(+it.dataset.word, { flash: +it.dataset.len });
};

// ---------------------------------------------------------------- go to (set the position)
function openGoto() {
  const f = $("#goto-form"); f.reset();
  $("#goto-pages").textContent = S.noText ? "" : `(1–${pageCount()}, now ${PG.base[S.ch] + S.page + 1})`;
  $("#goto-dur").textContent = `(up to ${fmt(S.book.duration)}, now ${fmt(P.time())})`;
  openSheet("goto");
}
$("#pageline").onclick = openGoto;
$("#now-goto").onclick = openGoto;
$("#goto-form").onsubmit = (e) => {
  e.preventDefault();
  const f = e.target;
  const link = {};
  if (f.page.value.trim()) link.page = parseInt(f.page.value, 10) || 1;
  else if (f.percent.value.trim()) link.percent = f.percent.value;
  else if (f.time.value.trim()) { const t = parseTime(f.time.value); if (t == null) { toast("Write the time like 1:23:45."); return; } link.time = t; }
  else return;
  closeSheets(); setChrome(false); applyLink(link);
};
/** {time} | {word} | {percent}: the one way the position is set from outside the reader. */
async function applyLink(link) {
  const b = S.book;
  if (link.page != null) { await gotoPageNumber(link.page); link = { ...link, word: topVisibleWord() }; }
  if (link.time != null && link.time !== "") {
    const t = Math.max(0, Math.min(+link.time || 0, b.duration - 1));
    P.seek(t); S.textMoved = false; S.following = true;
    const w = wordAtTime(t);
    if (w >= 0) { await showWord(w); setNowWord(w, true); }
    else if (!S.tArr) await showWord(Math.round((t / b.duration) * (b.word_count - 1)));
  } else {
    let word = link.word != null && link.word !== "" ? +link.word
      : Math.round((Math.max(0, Math.min(100, parseFloat(link.percent) || 0)) / 100) * (b.word_count - 1));
    await gotoWord(Math.max(0, Math.min(b.word_count - 1, word || 0)), { audio: true });
  }
  if (link.play === "1" || link.play === true) { setFollowing(true); P.play(); }
  updatePills(); updateAudioUI(true); savePosition(true, S.textMoved ? "text" : "audio");
}
function followLink(link) {
  const id = link.book || (S.book && S.book.id) || (JSON.parse(Native.library())[0] || {}).id;
  if (!id) return;
  if (S.book && S.book.id === id) { closeSheets(); applyLink(link); }
  else { if (S.book) closeReader(); openBook(id, link); }
}

// ---------------------------------------------------------------- input
function onUserMovedText() {
  if (!S.book || S.noText) return;
  S.hold = null;
  if (P.playing()) {
    // On the narrator's page the page keeps following. Anywhere else it is yours, until the
    // narrator gets to it or you go back (setNowWord, and the button on the page).
    const here = narratorOnPage();
    if (here !== S.following) setFollowing(here);
    if (!here) offerRejoin();
  } else { S.textMoved = true; S.movedFrom = null; }
  updatePills();
  clearTimeout(S.saveTimer);
  S.saveTimer = setTimeout(() => savePosition(true, "text"), 1500);
}

function playFromWord(span) {
  const w = S.chStart + Array.prototype.indexOf.call(S.spans, span);
  const t = timeOfWord(w);
  if (t == null) { toast(notSyncedMsg(), 5000); return; }
  if (P.seek(Math.max(0, t - 0.1)) === false) return;
  S.textMoved = false;
  setFollowing(true);
  setNowWord(w);
  holdPage(w);
  P.play();
  updatePills();
}
/** The word under a tap, or the one just before it when the tap lands in the gap between two words. */
function wordAtTap(e) {
  const hit = e.target.closest("w");
  if (hit) return hit;
  const range = document.caretRangeFromPoint ? document.caretRangeFromPoint(e.clientX, e.clientY) : null;
  let n = range && range.startContainer;
  if (!n || !textEl.contains(n)) return null;
  if (n.nodeType !== 3) n = n.childNodes[range.startOffset] || n.lastChild || n;
  const own = (n.nodeType === 3 ? n.parentElement : n).closest("w");
  if (own) return own;
  for (let s = n; s; s = s.previousSibling) if (s.nodeName === "W") return s;
  for (let s = n; s; s = s.nextSibling) if (s.nodeName === "W") return s;
  return null;
}
/* Taps on the page: the left and right sides turn it, the middle shows or hides the controls.
 * A double tap on a word in the middle starts the narrator there (if that is switched on).
 * The controls come up on the first tap, without waiting to see whether a second one follows;
 * for that moment they let taps through to the page, and a second tap takes them away again. */
let tapTimer = 0, swipedAt = 0, tapX = 0, tapY = 0;
function endTapWait() { clearTimeout(tapTimer); tapTimer = 0; $("#reader").classList.remove("arming"); }
scroller.addEventListener("click", (e) => {
  if (!S.book) return;
  e.preventDefault(); // a link inside the book must not take the app somewhere else
  if (String(getSelection()) || Date.now() - swipedAt < 400) return; // a swipe is not also a tap
  if (S.noText) return;
  const x = e.clientX / window.innerWidth, middle = x >= 0.28 && x <= 0.72;
  if (S.chrome) {
    const second = !!tapTimer;
    endTapWait();
    // a quick tap somewhere else was meant for a control that had only just appeared: leave them up
    if (second && Math.hypot(e.clientX - tapX, e.clientY - tapY) > 48) return;
    const span = second && middle ? wordAtTap(e) : null;
    if (second && !span) return; // a double tap on no word: the controls stay
    setChrome(false);
    if (span) playFromWord(span);
    return;
  }
  if (!middle) { turnPage(x < 0.28 ? -1 : 1); return; }
  if (!prefs.tapPlay || !S.tArr) { setChrome(true); return; }
  setChrome(true, true);
  tapX = e.clientX; tapY = e.clientY;
  $("#reader").classList.add("arming");
  tapTimer = setTimeout(endTapWait, TAP_MS);
});
/* ---- troubleshooting strip (gear menu, "Show page-turn timing"): what the screen and the web
 * engine are, and how long a swipe took from the first movement to the page at rest. The
 * movement itself is Android's scrolling now, which script cannot time frame by frame. */
function diagShow(kind, ms) {
  if (!prefs.diag || !S.book) return;
  let gpu = "", screenHz = "";
  try {
    const gl = document.createElement("canvas").getContext("webgl"), ext = gl && gl.getExtension("WEBGL_debug_renderer_info");
    gpu = ext ? String(gl.getParameter(ext.UNMASKED_RENDERER_WEBGL)).slice(0, 44) : "";
  } catch (e) {}
  try { screenHz = Native.screenRates(); } catch (e) {}
  const wv = (navigator.userAgent.match(/Chrome\/(\d+)/) || [])[1] || "?";
  $("#diag").textContent =
    `${kind}: page at rest ${Math.round(ms)} ms after it first moved · moved by Android's own scrolling\n` +
    `WebView ${wv} · ${innerWidth}x${innerHeight} @${devicePixelRatio.toFixed(2)} · ${S.spans.length} words, ${S.pages} pages${PG.exact ? "" : " · still counting pages"}\n` +
    `${gpu}${screenHz ? " · screen " + screenHz + " (now/max)" : ""}`;
  $("#diag").classList.remove("hidden");
}
document.addEventListener("keydown", (e) => { // a keyboard or a page-turn remote
  if (!S.book || !visible("reader") || SHEETS.some(visible) || e.target.closest("input, select, textarea")) return;
  if (e.key === "ArrowRight" || e.key === "PageDown" || e.key === " ") { e.preventDefault(); turnPage(1); }
  else if (e.key === "ArrowLeft" || e.key === "PageUp") { e.preventDefault(); turnPage(-1); }
});

$("#play").onclick = togglePlay; $("#now-play").onclick = togglePlay;
$("#rew").onclick = () => seekBy(-15); $("#now-rew").onclick = () => seekBy(-15);
$("#fwd").onclick = () => seekBy(30); $("#now-fwd").onclick = () => seekBy(30);
$("#now-prev").onclick = prevChapter; $("#now-next").onclick = nextChapter;
$("#go-audio").onclick = goToAudio;
$("#rejoin").onclick = () => goToAudio();
$("#listen-here").onclick = () => listenFromHere(true);
$("#open-now").onclick = $("#open-now-top").onclick = () => { openSheet("now"); updateAudioUI(true); };
$("#open-info").onclick = () => { renderLibrary(); openDetails(S.book.id); };
$("#scrub").addEventListener("input", (e) => { S.scrubbing = true; $("#time").textContent = fmt((e.target.value / 1000) * S.book.duration); });
$("#scrub").addEventListener("change", (e) => { S.scrubbing = false; S.textMoved = false; seekTo((e.target.value / 1000) * S.book.duration); });
$("#ch-scrub").addEventListener("input", () => { S.chScrubbing = true; });
$("#ch-scrub").addEventListener("change", (e) => {
  const c = S.audioChapters[audioChapterAt(P.time())];
  S.chScrubbing = false; S.textMoved = false;
  if (!c) return;
  seekTo(c.t0 + (e.target.value / 1000) * (c.t1 - c.t0 - 0.5));
});

// ---------------------------------------------------------------- persistence
function savePosition(force, source) {
  if (!S.book || (S.ch < 0 && !S.noText)) return;
  if (!force && performance.now() - S.lastSave < 5000) return;
  S.lastSave = performance.now();
  source = source || (S.textMoved ? "text" : "audio");
  const word = source === "audio" && S.nowWord >= 0 ? S.nowWord : topVisibleWord();
  Native.savePosition(S.book.id, word, P.time(), source);
}
document.addEventListener("visibilitychange", () => { if (document.hidden) savePosition(true); });

// ---------------------------------------------------------------- boot
/** The book to start on: the one in the player if it is playing, else the one read most recently.
 * A book that was never opened does not count, however lately it was added. */
function lastReadBook() {
  P.poll();
  const lib = JSON.parse(Native.library());
  if (P.s.book && P.s.wants && lib.some((b) => b.id === P.s.book)) return P.s.book;
  const read = lib.filter((b) => b.position && b.position.at > 0).sort((a, b) => b.position.at - a.position.at);
  return read.length ? read[0].id : null;
}
renderLibrary();
try { // which version this is, at the foot of the library; and a word after an update
  const v = Native.appVersion();
  $("#app-version").textContent = "BookSync " + v;
  if (prefs.appVersion && prefs.appVersion !== v) toast(`BookSync has been updated to ${v}.`, 6000);
  if (prefs.appVersion !== v) { prefs.appVersion = v; applyPrefs(); }
} catch (e) {}
try {
  const link = Native.pendingLink();
  if (link) followLink(JSON.parse(link));
  else if (prefs.openLast !== false) { const id = lastReadBook(); if (id) openBook(id); }
} catch (e) {}
