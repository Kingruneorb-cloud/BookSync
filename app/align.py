"""Align the audiobook transcript to the book text.

Idea (as suggested): runs of 5 words are almost always unique in a book, so a
5-word sequence that occurs exactly once in the book *and* once in the
transcript pins one point in the text to one point in the audio. We then:

1. collect all such unique 5-gram anchors,
2. keep only the longest chain that moves forward in both book and audio
   (drops the odd false match from repeated phrases or transcription slips),
3. recursively fill the gaps between anchors with shorter n-grams, and finally
   a word-level diff for the small remaining gaps,
4. interpolate a time for every book word that still has no match (numbers
   spoken differently, names Whisper misspelled, etc).

The result is one timestamp per book word, monotonic in book order, which makes
both directions of sync a binary search.
"""
from __future__ import annotations

import bisect
import difflib
from collections import defaultdict

ANCHOR_N = 5
MIN_N = 3
DIFF_LIMIT = 4000  # words; larger gaps are not diffed word-by-word


def _unique_ngrams(seq: list[str], lo: int, hi: int, n: int) -> dict[tuple, int]:
    seen: dict[tuple, int] = {}
    dup: set[tuple] = set()
    for i in range(lo, hi - n + 1):
        g = tuple(seq[i:i + n])
        if g in seen:
            dup.add(g)
        else:
            seen[g] = i
    for g in dup:
        del seen[g]
    return seen


def _longest_chain(pairs: list[tuple[int, int]]) -> list[tuple[int, int]]:
    """Longest subsequence strictly increasing in both coordinates (pairs sorted by first)."""
    pairs.sort()
    tails: list[int] = []  # transcript index of chain tail for each length
    tails_idx: list[int] = []
    prev = [-1] * len(pairs)
    for k, (_, t) in enumerate(pairs):
        pos = bisect.bisect_left(tails, t)
        if pos == len(tails):
            tails.append(t)
            tails_idx.append(k)
        else:
            tails[pos] = t
            tails_idx[pos] = k
        prev[k] = tails_idx[pos - 1] if pos else -1
    out = []
    k = tails_idx[-1] if tails_idx else -1
    while k != -1:
        out.append(pairs[k])
        k = prev[k]
    return out[::-1]


def _align_range(book, trans, b0, b1, t0, t1, n, out: list[tuple[int, int]], edges=frozenset()) -> None:
    """Append matched (book_idx, trans_idx) pairs within [b0,b1) x [t0,t1), in order.

    `edges` marks a region before the first / after the last anchor ("lead"/"tail"):
    there the book may have un-narrated front/back matter and the audio may have an
    intro/credits, so only multi-word matches are trusted.
    """
    if b1 <= b0 or t1 <= t0:
        return
    if n >= MIN_N:
        bg = _unique_ngrams(book, b0, b1, n)
        tg = _unique_ngrams(trans, t0, t1, n)
        pairs = [(bi, tg[g]) for g, bi in bg.items() if g in tg]
        chain = _longest_chain(pairs)
        # drop anchors that overlap the previous one inconsistently
        anchors, last_b, last_t = [], b0 - 1, t0 - 1
        for bi, ti in chain:
            if bi > last_b and ti > last_t:
                anchors.append((bi, ti))
                last_b, last_t = bi + n - 1, ti + n - 1
        if anchors:
            cb, ct = b0, t0
            for j, (bi, ti) in enumerate(anchors):
                _align_range(book, trans, cb, bi, ct, ti, n - 1, out, edges & {"lead"} if j == 0 else frozenset())
                for k in range(n):
                    out.append((bi + k, ti + k))
                cb, ct = bi + n, ti + n
            _align_range(book, trans, cb, b1, ct, t1, n - 1, out, edges & {"tail"})
            return
        if n > MIN_N:
            _align_range(book, trans, b0, b1, t0, t1, n - 1, out, edges)
            return
    if edges:
        return
    # small gap between two anchors: word-level diff. In bigger gaps a lone
    # common word ("the") is not evidence, so require runs of 2+.
    if (b1 - b0) <= DIFF_LIMIT and (t1 - t0) <= DIFF_LIMIT:
        min_run = 1 if max(b1 - b0, t1 - t0) <= 40 else 2
        sm = difflib.SequenceMatcher(None, book[b0:b1], trans[t0:t1], autojunk=False)
        for blk in sm.get_matching_blocks():
            if blk.size >= min_run:
                for k in range(blk.size):
                    out.append((b0 + blk.a + k, t0 + blk.b + k))


def align(book_words: list[str], trans_words: list[dict]) -> dict:
    """book_words: normalized words (may be "" for punctuation-only tokens).
    trans_words: [{"w": normalized, "s": start_seconds, "e": end_seconds}] in audio order.

    Returns {"times": [float|None per book word], "matched": int, "coverage": float, "narrated": float, ...}.
    "coverage" counts only the part of the book the audio reads (from the first matched word to
    the last): endnotes or a preface the narrator skips are not sync mistakes. "narrated" is how
    much of the whole book that part is, and "coverage_all" the old whole-book figure.
    """
    # Work on non-empty words only, remembering where they came from.
    b_idx = [i for i, w in enumerate(book_words) if w]
    t_idx = [i for i, w in enumerate(trans_words) if w["w"]]
    book = [book_words[i] for i in b_idx]
    trans = [trans_words[i]["w"] for i in t_idx]

    pairs: list[tuple[int, int]] = []
    _align_range(book, trans, 0, len(book), 0, len(trans), ANCHOR_N, pairs, frozenset({"lead", "tail"}))

    times: list[float | None] = [None] * len(book_words)
    matched = 0
    last_time = -1.0
    for bi, ti in pairs:
        t = trans_words[t_idx[ti]]["s"]
        if t < last_time:  # timestamps must never run backwards
            t = last_time
        times[b_idx[bi]] = t
        last_time = t
        matched += 1

    _interpolate(times)
    content_words = len(book)
    read = pairs[-1][0] - pairs[0][0] + 1 if pairs else 0  # content words between the first and last match
    return {
        "times": [None if t is None else round(t, 2) for t in times],
        "matched": matched,
        "coverage": round(matched / read, 4) if read else 0.0,
        "narrated": round(read / content_words, 4) if content_words else 0.0,
        "coverage_all": round(matched / content_words, 4) if content_words else 0.0,
        "first": next((i for i, t in enumerate(times) if t is not None), None),
        "last": next((i for i in range(len(times) - 1, -1, -1) if times[i] is not None), None),
    }


def _interpolate(times) -> None:
    """Fill unmatched words between two matched words, spreading time evenly."""
    known = [i for i, t in enumerate(times) if t is not None]
    for a, b in zip(known, known[1:]):
        if b - a <= 1:
            continue
        ta, tb = times[a], times[b]
        span = b - a
        # Don't invent timing across giant holes (e.g. a chapter missing from the audio):
        # if the text gap is huge but little audio passes, leave those words unaligned.
        if span > 3000 and (tb - ta) < span * 0.05:
            continue
        for k in range(1, span):
            times[a + k] = ta + (tb - ta) * k / span


def word_at_time(times: list, t: float) -> int | None:
    """Index of the book word being spoken at time t (for tests; the browser does the same)."""
    known = [(tt, i) for i, tt in enumerate(times) if tt is not None]
    if not known:
        return None
    pos = bisect.bisect_right([k[0] for k in known], t) - 1
    return known[max(pos, 0)][1]
