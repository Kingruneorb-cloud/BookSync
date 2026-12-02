"use strict";
/* BookSync front end: library + synced reader/player.
 *
 * The server gives one timestamp per book word (alignment.times). Both sync
 * directions are a lookup in that array:
 *   audio -> text : binary search the time to find the word being spoken
 *   text  -> audio: read the time of the word you tapped / are reading
 */
const $ = (s) => document.querySelector(s);
const audio = $("#audio");
const scroller = $("#scroller");
const textEl = $("#text");
const AUDIO_EXT = /\.(mp3|m4a|m4b|aac|ogg|opus|flac|wav|mp4)$/i;

const S = {
  book: null, times: null, tArr: null, first: -1, last: -1,
  ch: -1, chStart: 0, spans: [], nowWord: -1,
  following: true, textMoved: false, progScrollUntil: 0,
  offsets: [0], curTrack: -1, scrubbing: false,
  pollTimer: null, saveTimer: null, lastSave: 0,
};

// ------------------------------------------------------------------ helpers
async function api(path, opts = {}) {
  const r = await fetch(path, opts);
  if (r.status === 401) { showLogin(); throw new Error("Pairing code needed"); }
  if (!r.ok) throw new Error((await r.json().catch(() => ({}))).detail || r.statusText);
  return r.json();
}
function fmt(sec) {
  sec = Math.max(0, Math.floor(sec || 0));
  const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = sec % 60;
  return (h ? h + ":" + String(m).padStart(2, "0") : m) + ":" + String(s).padStart(2, "0");
}
function esc(s) { return String(s ?? "").replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c])); }
let toastTimer;
function toast(msg, ms = 3500) {
  const t = $("#toast");
  t.textContent = msg; t.classList.remove("hidden");
  clearTimeout(toastTimer); toastTimer = setTimeout(() => t.classList.add("hidden"), ms);
}

// ------------------------------------------------------------------ settings
const prefs = JSON.parse(localStorage.getItem("booksync-prefs") || '{"theme":"light","font":1.2,"speed":1}');
function applyPrefs() {
  document.documentElement.dataset.theme = prefs.theme;
  document.documentElement.style.setProperty("--font", prefs.font + "rem");
  $("#speed").value = String(prefs.speed);
  audio.playbackRate = prefs.speed;
  localStorage.setItem("booksync-prefs", JSON.stringify(prefs));
}
applyPrefs();
$("#theme").onclick = () => { prefs.theme = { light: "sepia", sepia: "dark", dark: "light" }[prefs.theme]; applyPrefs(); };
$("#font-up").onclick = () => keepPlace(() => { prefs.font = Math.min(2.2, +(prefs.font + 0.1).toFixed(2)); applyPrefs(); });
$("#font-down").onclick = () => keepPlace(() => { prefs.font = Math.max(0.8, +(prefs.font - 0.1).toFixed(2)); applyPrefs(); });
$("#speed").onchange = (e) => { prefs.speed = +e.target.value; applyPrefs(); };
function keepPlace(fn) { const w = topVisibleWord(); fn(); scrollToWord(w, 0); }

// ================================================================== LIBRARY
async function showLibrary() {
  audio.pause();
  savePosition(true);
  S.book = null;
  $("#reader").classList.add("hidden");
  $("#library").classList.remove("hidden");
  document.title = "BookSync";
  history.replaceState(null, "", "#");
  await refreshLibrary();
}

// Other devices on the Wi-Fi must enter the pairing code once (remembered by a cookie).
function showLogin() {
  $("#login").classList.remove("hidden");
  $("#import").classList.add("hidden");
  $("#books").innerHTML = "";
  if (!$("#reader").classList.contains("hidden")) { S.book = null; $("#reader").classList.add("hidden"); $("#library").classList.remove("hidden"); }
}
$("#login").onsubmit = async (e) => {
  e.preventDefault();
  const r = await fetch("/api/login", { method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code: e.target.code.value }) });
  if (!r.ok) { $("#login-status").textContent = "That code is wrong. Check the PC and try again."; return; }
  $("#login").classList.add("hidden");
  $("#import").classList.remove("hidden");
  refreshLibrary();
};

async function showPairing() {
  const p = await api("/api/pairing").catch(() => null);
  if (!p) return;
  $("#pair-url").textContent = p.urls.join("  or  ") || "(no network found)";
  $("#pair-code").textContent = p.code;
  $("#pairing").classList.remove("hidden");
}
showPairing();

async function refreshLibrary() {
  clearTimeout(S.pollTimer);
  if (S.book) return;
  const list = await api("/api/books").catch(() => null);
  if (!list) return;
  const box = $("#books");
  if (!list.length) { box.innerHTML = '<div class="empty">No books yet. Add an ebook and its audiobook above.</div>'; return; }
  box.innerHTML = list.map((b) => {
    const pct = Math.round((b.progress || 0) * 100);
    const busy = b.status === "queued" || b.status === "transcribing" || b.status === "aligning";
    return `<div class="book" data-id="${b.id}">
      <h3>${esc(b.title)}</h3>
      ${b.author ? `<div class="by">${esc(b.author)}</div>` : ""}
      <div class="facts">${b.word_count.toLocaleString()} words · ${fmt(b.duration)} audio · ${b.chapters.length} sections</div>
      ${busy ? `<div class="bar"><i style="width:${pct}%"></i></div>` : ""}
      <div class="msg">${b.status === "error" ? "⚠ " : ""}${esc(b.message || "")}${busy && pct ? ` (${pct}%)` : ""}</div>
      ${b.audio_released ? '<div class="msg">The audio was handed over to your phone. Only the text and sync data are kept here.</div>' : ""}
      <div class="actions">
        <button class="primary open">Open</button>
        ${b.status === "error" ? '<button class="retry">Retry</button>' : ""}
        <button class="del">Delete</button>
      </div></div>`;
  }).join("");
  if (list.some((b) => ["queued", "transcribing", "aligning"].includes(b.status))) {
    S.pollTimer = setTimeout(refreshLibrary, 3000);
  }
}

$("#books").onclick = async (e) => {
  const card = e.target.closest(".book"); if (!card) return;
  const id = card.dataset.id;
  if (e.target.closest(".open")) openBook(id);
  else if (e.target.closest(".retry")) { await api(`/api/books/${id}/retranscribe`, { method: "POST" }); refreshLibrary(); }
  else if (e.target.closest(".del")) {
    const title = card.querySelector("h3").textContent;
    if (confirm(`Delete "${title}" and its copied audio/transcript from the library?\n(Your original files are not touched.)`)) {
      await api(`/api/books/${id}`, { method: "DELETE" }); refreshLibrary();
    }
  }
};

$("#import").onsubmit = (e) => {
  e.preventDefault();
  const f = e.target, status = $("#upload-status");
  const picked = new Set(); // choosing the same files in both pickers must not upload them twice
  const audioFiles = [...f.audio.files, ...f.audiodir.files].filter((x) => {
    const key = x.name + "|" + x.size;
    if (!AUDIO_EXT.test(x.name) || picked.has(key)) return false;
    picked.add(key);
    return true;
  });
  if (!audioFiles.length) { status.textContent = "Choose the audiobook file(s) or folder."; return; }
  const fd = new FormData();
  fd.append("ebook", f.ebook.files[0]);
  audioFiles.forEach((a) => fd.append("audio", a, a.name));
  fd.append("title", f.title.value);
  const xhr = new XMLHttpRequest();
  xhr.open("POST", "/api/books");
  const btn = f.querySelector("button[type=submit]"); btn.disabled = true;
  xhr.upload.onprogress = (ev) => { if (ev.lengthComputable) status.textContent = `Uploading ${audioFiles.length} audio file(s)… ${Math.round(ev.loaded / ev.total * 100)}%`; };
  xhr.upload.onload = () => { status.textContent = "Reading the ebook…"; };
  xhr.onload = () => {
    btn.disabled = false;
    if (xhr.status === 401) { status.textContent = ""; showLogin(); return; }
    if (xhr.status >= 200 && xhr.status < 300) {
      status.textContent = "Imported. Transcription runs in the background; you can start reading now.";
      f.reset(); refreshLibrary();
    } else {
      let msg = xhr.statusText; try { msg = JSON.parse(xhr.responseText).detail || msg; } catch {}
      status.textContent = "Import failed: " + msg;
    }
  };
  xhr.onerror = () => { btn.disabled = false; status.textContent = "Upload failed (is the server still running?)"; };
  xhr.send(fd);
};

// ================================================================== READER
async function openBook(id) {
  clearTimeout(S.pollTimer);
  const book = await api(`/api/books/${id}`);
  Object.assign(S, { book, ch: -1, nowWord: -1, curTrack: -1, following: true, textMoved: false });
  S.offsets = [0];
  for (const t of book.tracks) S.offsets.push(S.offsets[S.offsets.length - 1] + t.duration);
  $("#library").classList.add("hidden");
  $("#reader").classList.remove("hidden");
  $("#r-title").textContent = book.title;
  document.title = book.title + " · BookSync";
  history.replaceState(null, "", "#book=" + id);
  $("#total").textContent = fmt(book.duration);
  $("#chapter-select").innerHTML = book.chapters.map((c, i) => `<option value="${i}">${esc(c.title)}</option>`).join("");
  if ("mediaSession" in navigator) navigator.mediaSession.metadata = new MediaMetadata({ title: book.title, artist: book.author });
  updateStatus();
  await loadAlignment();

  // Resume from whichever moved last: the page you were reading, or the narrator.
  const p = book.position || { word: 0, time: 0, source: "text" };
  if (p.source === "audio" && S.tArr) {
    await seekGlobal(p.time);
    const w = wordAtTime(p.time);
    await showWord(w >= 0 ? w : p.word, 0.3);
    setNowWord(w);
  } else {
    await showWord(p.word, 0);
    await seekGlobal(p.time || 0);
    S.textMoved = p.word > 0;
  }
  updatePills(); updateTimeUI(globalTime());
  pollBook();
}

async function loadAlignment() {
  const a = await api(`/api/books/${S.book.id}/alignment`);
  if (a.first == null) { S.tArr = null; textEl.classList.add("unsynced"); return; }
  S.times = a.times; S.first = a.first; S.last = a.last;
  // forward-fill gaps so the array is sorted and binary-searchable
  const arr = new Float64Array(a.times.length);
  let prev = a.times[a.first];
  for (let i = 0; i < arr.length; i++) {
    const t = a.times[i];
    if (t != null && i >= a.first) prev = t;
    arr[i] = i < a.first ? a.times[a.first] : prev;
  }
  S.tArr = arr;
  textEl.classList.remove("unsynced");
}

function updateStatus() {
  const b = S.book, chip = $("#r-status");
  if (b.status === "ready") chip.textContent = "Synced";
  else if (b.status === "error") chip.textContent = "Transcription error";
  else if (b.status === "queued") chip.textContent = "Waiting to transcribe";
  else chip.textContent = `Transcribing ${Math.round((b.progress || 0) * 100)}% — sync works up to there`;
  chip.title = b.message || "";
}

async function pollBook() {
  clearTimeout(S.pollTimer);
  if (!S.book || S.book.status === "ready" || S.book.status === "error") return;
  S.pollTimer = setTimeout(async () => {
    if (!S.book) return;
    const fresh = await api(`/api/books/${S.book.id}`).catch(() => null);
    if (!fresh || !S.book || fresh.id !== S.book.id) return;
    const reload = fresh.coverage !== S.book.coverage || (fresh.status === "ready") !== (S.book.status === "ready");
    Object.assign(S.book, { status: fresh.status, progress: fresh.progress, message: fresh.message, coverage: fresh.coverage });
    updateStatus();
    if (reload) await loadAlignment();
    pollBook();
  }, 5000);
}

// ---------------------------------------------------------------- chapters
function chapterOf(word) {
  const chs = S.book.chapters;
  let lo = 0, hi = chs.length - 1;
  while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (chs[mid].start <= word) lo = mid; else hi = mid - 1; }
  return lo;
}

async function loadChapter(n) {
  if (n === S.ch) return;
  const html = await fetch(`/api/books/${S.book.id}/chapters/${n}`).then((r) => r.text());
  S.progScrollUntil = performance.now() + 250;
  textEl.innerHTML = html;
  S.ch = n; S.chStart = S.book.chapters[n].start;
  S.spans = textEl.getElementsByTagName("w");
  $("#chapter-select").value = String(n);
  $("#prev-ch").disabled = n === 0;
  $("#next-ch").disabled = n === S.book.chapters.length - 1;
  if (S.nowWord >= 0) S.spans[S.nowWord - S.chStart]?.classList.add("now");
}

/** Make sure `word` is on screen, placed `frac` of the way down the viewport. */
async function showWord(word, frac) {
  await loadChapter(chapterOf(Math.max(0, word)));
  scrollToWord(word, frac);
}

function scrollToWord(word, frac, smooth = false) {
  const span = S.spans[word - S.chStart];
  let top = 0;
  if (span) top = span.getBoundingClientRect().top - scroller.getBoundingClientRect().top + scroller.scrollTop - frac * scroller.clientHeight;
  S.progScrollUntil = performance.now() + (smooth ? 900 : 250);
  scroller.scrollTo({ top: Math.max(0, top), behavior: smooth ? "smooth" : "auto" });
}

/** First word on the top visible line of the page. */
function topVisibleWord() {
  const spans = S.spans;
  if (!spans.length) return S.chStart;
  const top = scroller.getBoundingClientRect().top + 4;
  let lo = 0, hi = spans.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (spans[mid].getBoundingClientRect().bottom > top) hi = mid; else lo = mid + 1;
  }
  return S.chStart + lo;
}

// ---------------------------------------------------------------- sync math
function wordAtTime(t) {
  const a = S.tArr; if (!a) return -1;
  if (t < a[S.first] - 0.05) return -1; // narrator intro before the text starts
  let lo = S.first, hi = S.last;
  while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (a[mid] <= t) lo = mid; else hi = mid - 1; }
  return lo;
}

/** Audio time for a book word, or null if that part isn't transcribed yet. */
function timeOfWord(w) {
  if (!S.tArr || w > S.last) return null;
  if (w < S.first) return 0; // front matter: start of the audiobook
  for (let i = w; i <= S.last; i++) if (S.times[i] != null) return S.times[i];
  return null;
}

// ---------------------------------------------------------------- audio
function globalTime() { return S.curTrack < 0 ? 0 : S.offsets[S.curTrack] + (audio.currentTime || 0); }

function setTrack(k) {
  return new Promise((resolve) => {
    if (k === S.curTrack) return resolve();
    S.curTrack = k;
    const rate = audio.playbackRate;
    audio.src = `/api/books/${S.book.id}/audio/${k}`;
    audio.addEventListener("loadedmetadata", () => { audio.playbackRate = rate; resolve(); }, { once: true });
    audio.addEventListener("error", () => resolve(), { once: true });
  });
}

async function seekGlobal(t) {
  t = Math.max(0, Math.min(t, S.book.duration - 0.25));
  let k = 0;
  while (k < S.book.tracks.length - 1 && S.offsets[k + 1] <= t) k++;
  await setTrack(k);
  audio.currentTime = t - S.offsets[k];
  tick();
}

audio.addEventListener("ended", async () => {
  if (S.curTrack < S.book.tracks.length - 1) { await setTrack(S.curTrack + 1); audio.currentTime = 0; audio.play(); }
});
audio.addEventListener("play", () => { $("#play").innerHTML = "&#10074;&#10074;"; requestAnimationFrame(tick); updatePills(); });
audio.addEventListener("pause", () => { $("#play").innerHTML = "&#9654;"; updatePills(); savePosition(true, "audio"); });
audio.addEventListener("seeked", () => tick());

async function togglePlay() {
  if (!S.book) return;
  if (!audio.paused) { audio.pause(); return; }
  if (S.textMoved) {
    if (!(await listenFromHere(false))) return;
  }
  setFollowing(true);
  await audio.play().catch((e) => toast("Can't play this audio: " + e.message));
}

/** text -> audio: start the narrator at the top of the page being read. */
async function listenFromHere(play = true) {
  const w = topVisibleWord();
  const t = timeOfWord(w);
  if (t == null) {
    toast(S.tArr ? `The audio hasn't been transcribed up to this page yet (${Math.round((S.book.progress || 0) * 100)}% done).`
                 : "Sync isn't ready yet: the audiobook is still being transcribed.");
    return false;
  }
  await seekGlobal(Math.max(0, t - 0.1));
  S.textMoved = false;
  setFollowing(true);
  if (play) await audio.play();
  return true;
}

/** audio -> text: scroll the page to the word being spoken. */
async function goToAudio() {
  const w = wordAtTime(globalTime());
  setFollowing(true);
  S.textMoved = false;
  if (w >= 0) { await showWord(w, 0.3); setNowWord(w, true); }
  else toast(S.tArr ? "The narrator is before the start of the text (intro)." : "Sync isn't ready yet.");
  updatePills();
}

function setFollowing(on) {
  S.following = on;
  $("#follow").checked = on;
  updatePills();
}

function updatePills() {
  const playing = !audio.paused;
  $("#go-audio").classList.toggle("hidden", !(S.tArr && !S.following && playing));
  $("#listen-here").classList.toggle("hidden", !(S.tArr && (playing ? !S.following : S.textMoved)));
}

// ---------------------------------------------------------------- the loop
function tick() {
  if (!S.book) return;
  const t = globalTime();
  if (!S.scrubbing) updateTimeUI(t);
  const w = wordAtTime(t);
  if (w !== S.nowWord) setNowWord(w);
  if (!audio.paused) {
    requestAnimationFrame(tick);
    if (performance.now() - S.lastSave > 10000) savePosition(false, "audio");
  }
}

async function setNowWord(w, force = false) {
  const old = S.spans[S.nowWord - S.chStart];
  if (old) old.classList.remove("now");
  S.nowWord = w;
  if (w < 0) return;
  if (S.following && !S.textMoved && chapterOf(w) !== S.ch) await loadChapter(chapterOf(w));
  const span = S.spans[w - S.chStart];
  if (!span) return;
  span.classList.add("now");
  if (S.following && !S.textMoved) {
    const r = span.getBoundingClientRect(), v = scroller.getBoundingClientRect();
    if (force || r.top < v.top + 40 || r.bottom > v.bottom - 90) scrollToWord(w, 0.3, !force);
  }
}

function updateTimeUI(t) {
  $("#time").textContent = fmt(t);
  $("#scrub").value = String(Math.round((t / (S.book.duration || 1)) * 1000));
}

// ---------------------------------------------------------------- user input
function onUserMovedText() {
  if (!S.book) return;
  if (!audio.paused) { if (S.following) setFollowing(false); }
  else S.textMoved = true;
  updatePills();
  clearTimeout(S.saveTimer);
  S.saveTimer = setTimeout(() => savePosition(true, "text"), 1500);
}

scroller.addEventListener("scroll", () => { if (performance.now() > S.progScrollUntil) onUserMovedText(); }, { passive: true });

textEl.addEventListener("click", async (e) => {
  const span = e.target.closest("w");
  if (!span || String(getSelection())) return;
  const w = S.chStart + Array.prototype.indexOf.call(S.spans, span);
  const t = timeOfWord(w);
  if (t == null) {
    toast(S.tArr ? `Not transcribed this far yet (${Math.round((S.book.progress || 0) * 100)}% done).` : "Sync isn't ready yet: the audiobook is still being transcribed.");
    return;
  }
  await seekGlobal(Math.max(0, t - 0.1));
  S.textMoved = false;
  setFollowing(true);
  setNowWord(w);
  audio.play();
});

$("#play").onclick = togglePlay;
$("#rew").onclick = () => seekGlobal(globalTime() - 15);
$("#fwd").onclick = () => seekGlobal(globalTime() + 30);
$("#go-audio").onclick = goToAudio;
$("#listen-here").onclick = () => listenFromHere(true);
$("#follow").onchange = (e) => { if (e.target.checked) goToAudio(); else setFollowing(false); };
$("#back").onclick = showLibrary;
$("#chapter-select").onchange = async (e) => { await loadChapter(+e.target.value); scrollToWord(S.chStart, 0); onUserMovedText(); };
$("#prev-ch").onclick = async () => { await loadChapter(S.ch - 1); scrollToWord(S.chStart, 0); onUserMovedText(); };
$("#next-ch").onclick = async () => { await loadChapter(S.ch + 1); scrollToWord(S.chStart, 0); onUserMovedText(); };
$("#scrub").addEventListener("input", (e) => { S.scrubbing = true; $("#time").textContent = fmt(e.target.value / 1000 * S.book.duration); });
$("#scrub").addEventListener("change", async (e) => {
  S.scrubbing = false;
  await seekGlobal(e.target.value / 1000 * S.book.duration);
  if (S.following) { S.textMoved = false; goToAudio(); }
});

document.addEventListener("keydown", (e) => {
  if (!S.book || e.target.matches("input[type=text], select")) return;
  if (e.code === "Space") { e.preventDefault(); togglePlay(); }
  else if (e.code === "ArrowLeft") { e.preventDefault(); seekGlobal(globalTime() - 15); }
  else if (e.code === "ArrowRight") { e.preventDefault(); seekGlobal(globalTime() + 30); }
});

if ("mediaSession" in navigator) {
  navigator.mediaSession.setActionHandler("play", togglePlay);
  navigator.mediaSession.setActionHandler("pause", () => audio.pause());
  navigator.mediaSession.setActionHandler("seekbackward", () => seekGlobal(globalTime() - 15));
  navigator.mediaSession.setActionHandler("seekforward", () => seekGlobal(globalTime() + 30));
}

// ---------------------------------------------------------------- persistence
function savePosition(force, source) {
  if (!S.book || S.ch < 0) return;
  if (!force && performance.now() - S.lastSave < 5000) return;
  S.lastSave = performance.now();
  source = source || (S.textMoved ? "text" : "audio");
  const word = source === "audio" && S.nowWord >= 0 ? S.nowWord : topVisibleWord();
  fetch(`/api/books/${S.book.id}/position`, {
    method: "PUT", keepalive: true, headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ word, time: globalTime(), source }),
  }).catch(() => {});
}
window.addEventListener("pagehide", () => savePosition(true));
document.addEventListener("visibilitychange", () => { if (document.hidden) savePosition(true); });

// ---------------------------------------------------------------- boot
const m = location.hash.match(/book=([a-f0-9]{12})/);
if (m) openBook(m[1]).catch(() => showLibrary()); else showLibrary();
