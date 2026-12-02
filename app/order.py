"""Put audio files in book order using what is actually said in them.

File names and upload order can't be trusted ("Track 10" sorting before "Track 2",
renamed files, a shuffled folder). Once every file is transcribed we know where in
the book each one belongs:

1. Text position: 5-word runs that are unique in the book pin a file to a place in
   the text. The median of those places is the file's position. This works even
   when the narrator never says a chapter number.
2. Spoken chapter number: "Chapter 41", "chapter forty-one", "Prologue"... heard in
   the first seconds of the file. Used for files the text can't place (for example
   when the ebook is a different edition).
3. Anything still unplaced (publisher intro, credits) stays next to the file it
   followed in name order.
"""
from __future__ import annotations

import re

from .books import normalize

UNITS = {"zero": 0, "one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7, "eight": 8,
         "nine": 9, "ten": 10, "eleven": 11, "twelve": 12, "thirteen": 13, "fourteen": 14, "fifteen": 15,
         "sixteen": 16, "seventeen": 17, "eighteen": 18, "nineteen": 19}
TENS = {"twenty": 20, "thirty": 30, "forty": 40, "fourty": 40, "fifty": 50, "sixty": 60, "seventy": 70,
        "eighty": 80, "ninety": 90}
ORDINALS = {"first": 1, "second": 2, "third": 3, "fourth": 4, "fifth": 5, "sixth": 6, "seventh": 7,
            "eighth": 8, "ninth": 9, "tenth": 10, "eleventh": 11, "twelfth": 12}
ROMAN = re.compile(r"^(?=[ivxlc])(c{0,3})(xc|xl|l?x{0,3})(ix|iv|v?i{0,3})$")
HEAD_WORDS = 40  # only look at the first words of a file for a spoken heading


def _roman(s: str) -> int | None:
    if not ROMAN.match(s) or s in ("i",):  # a lone "I" is nearly always the pronoun
        return None
    vals = {"i": 1, "v": 5, "x": 10, "l": 50, "c": 100}
    total = 0
    for a, b in zip(s, s[1:] + " "):
        total += -vals[a] if b in vals and vals[b] > vals[a] else vals[a]
    return total


def _number(tokens: list[str]) -> int | None:
    """Parse a number at the start of tokens: ["41"], ["forty", "one"], ["one", "hundred", "and", "two"]."""
    if not tokens:
        return None
    t = tokens[0]
    if t.isdigit():
        return int(t)
    if t in ORDINALS:
        return ORDINALS[t]
    def at(k):
        return tokens[k] if k < len(tokens) else ""

    total, i, seen = 0, 0, False
    if (at(0) in UNITS and 0 < UNITS[at(0)] < 10 or at(0) == "a") and at(1) == "hundred":
        total, i, seen = (UNITS.get(at(0), 1)) * 100, 2, True
        if at(i) == "and":
            i += 1
    if at(i) in TENS:
        total += TENS[at(i)]
        seen = True
        if at(i + 1) in UNITS and 0 < UNITS[at(i + 1)] < 10:
            total += UNITS[at(i + 1)]
    elif at(i) in UNITS:
        total += UNITS[at(i)]
        seen = True
    if seen:
        return total
    return _roman(tokens[0])


def spoken_chapter(raw_words: list[str]) -> tuple[str, float] | None:
    """Find a spoken heading near the start of a file. Returns (label, sort number)."""
    text = " ".join(raw_words[:HEAD_WORDS]).lower().replace("-", " ")
    tokens = re.findall(r"[a-z]+|\d+|[.,:;!?]", text)  # punctuation ends a number: "Chapter Twelve. One day"
    for i, t in enumerate(tokens):
        if t == "prologue":
            return "Prologue", 0.0
        if t == "epilogue":
            return "Epilogue", 1e6
        if t in ("chapter", "part", "book") and i + 1 < len(tokens):
            n = _number(tokens[i + 1:])
            if n is not None:
                # "Part 2" sorts between chapters only if nothing better is known, so keep it coarse
                return f"{t.capitalize()} {n}", float(n)
    return None


def locate_tracks(book_words: list[str], tracks_raw: list[list[str]], n: int = 5) -> list[int | None]:
    """Book word index around which each file's speech sits (median anchor), or None."""
    idx = [i for i, w in enumerate(book_words) if w]
    seq = [book_words[i] for i in idx]
    grams: dict[tuple, int] = {}
    dup: set[tuple] = set()
    for i in range(len(seq) - n + 1):
        g = tuple(seq[i:i + n])
        if g in grams:
            dup.add(g)
        else:
            grams[g] = idx[i]
    for g in dup:
        del grams[g]

    out: list[int | None] = []
    for raw in tracks_raw:
        words = [w for w in (normalize(x) for x in raw) if w]
        hits = sorted(grams[g] for g in {tuple(words[i:i + n]) for i in range(len(words) - n + 1)} if g in grams)
        out.append(hits[len(hits) // 2] if len(hits) >= 3 else None)
    return out


def order_tracks(book_words: list[str], tracks_raw: list[list[str]]) -> dict:
    """Returns {"order": [old indexes in book order], "labels": [...], "positions": [...], "moved": int}."""
    count = len(tracks_raw)
    pos = locate_tracks(book_words, tracks_raw)
    spoken = [spoken_chapter(raw) for raw in tracks_raw]
    num = [s[1] if s else None for s in spoken]
    located = [i for i in range(count) if pos[i] is not None]

    keys: list[tuple | None] = [None] * count
    for i in located:
        keys[i] = (float(pos[i]), 0.0, i)
    if located:
        numbered = [j for j in located if num[j] is not None]
        for i in range(count):
            if keys[i] is not None or num[i] is None or not numbered:
                continue
            before = [j for j in numbered if num[j] <= num[i]]
            if before:
                j = max(before, key=lambda j: num[j])
                keys[i] = (float(pos[j]), 1.0 + num[i], i)   # right after that chapter's file
            else:
                j = min(numbered, key=lambda j: num[j])
                keys[i] = (float(pos[j]) - 1.0, num[i], i)   # before the earliest numbered file
    elif sum(v is not None for v in num) * 2 >= count and count > 1:
        for i in range(count):  # the text didn't match at all: trust the spoken numbers
            if num[i] is not None:
                keys[i] = (num[i], 0.0, i)
    # Files nothing could place: an opening run stays first (publisher intro), a closing run
    # stays last (credits), and one in the middle stays with the file it followed by name.
    placed = [i for i in range(count) if keys[i] is not None]
    first_placed, last_placed = (placed[0], placed[-1]) if placed else (count, -1)
    for i in range(count):
        if keys[i] is not None:
            continue
        if i < first_placed:
            keys[i] = (float("-inf"), 0.0, i)
        elif i > last_placed:
            keys[i] = (float("inf"), 0.0, i)
        else:
            keys[i] = (keys[i - 1][0], keys[i - 1][1], i)

    order = sorted(range(count), key=lambda i: keys[i])
    return {
        "order": order,
        "labels": [s[0] if s else "" for s in spoken],
        "positions": pos,
        "moved": sum(1 for new, old in enumerate(order) if new != old),
    }
