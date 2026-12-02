"""Turn an EPUB or TXT file into reader-ready chapters.

Every word shown in the reader is wrapped in a <w> element. The n-th <w> in the
book (counting across chapters) is "book word n"; alignment works on those
indexes, so the reader and the aligner always agree on what a word is.
"""
from __future__ import annotations

import html
import posixpath
import re
import unicodedata
import zipfile
from pathlib import Path
from urllib.parse import unquote
from xml.etree import ElementTree as ET

from bs4 import BeautifulSoup, Comment, NavigableString, Tag

# Splits text into whitespace / dash separators and word tokens.
TOKEN_RE = re.compile(r"(\s+|[—–]|--)")
NORM_STRIP_RE = re.compile(r"[^\w]|_", re.UNICODE)

KEEP_TAGS = {
    "p", "div", "section", "article", "h1", "h2", "h3", "h4", "h5", "h6",
    "em", "i", "strong", "b", "u", "small", "sup", "sub", "br", "hr",
    "blockquote", "ul", "ol", "li", "span", "img", "pre", "code", "figure",
    "figcaption", "table", "thead", "tbody", "tr", "td", "th", "dl", "dt", "dd",
    "cite", "q", "abbr",
}
DROP_TAGS = {"script", "style", "head", "title", "meta", "link", "noscript", "iframe", "object"}
BLOCK_HEADINGS = ("h1", "h2", "h3")


def normalize(word: str) -> str:
    """Lowercase, strip accents and punctuation: "Don’t!" -> "dont"."""
    word = unicodedata.normalize("NFKD", word)
    word = "".join(c for c in word if not unicodedata.combining(c))
    return NORM_STRIP_RE.sub("", word.lower())


class _Builder:
    def __init__(self) -> None:
        self.words: list[str] = []  # normalized form of each book word
        self.chapters: list[dict] = []
        self.headings: list[dict] = []  # every h1-h3 seen while rendering: {title, word, level}
        self.toc: list[dict] = []       # contents list: chapters (level 1) and headings inside them

    def add_chapter(self, title: str, body_html: str, start: int) -> None:
        end = len(self.words)
        headings, self.headings = self.headings, []
        if end == start:  # no words: skip empty pages (covers, blank pages) unless they have images
            if "<img" not in body_html:
                return
        title = title or f"Section {len(self.chapters) + 1}"
        self.chapters.append({"title": title, "start": start, "end": end, "html": body_html})
        self.toc.append({"title": title, "word": start, "level": 1})
        for h in headings:
            same = normalize(h["title"]) == normalize(title) or normalize(h["title"]) in normalize(title)
            if h["title"] and not (same and h["word"] - start < 30):
                self.toc.append({"title": h["title"][:120], "word": h["word"], "level": 2 if h["level"] < 3 else 3})

    # -- word wrapping -------------------------------------------------------
    def wrap_text(self, text: str) -> str:
        out = []
        for part in TOKEN_RE.split(text):
            if not part:
                continue
            if part.isspace() or TOKEN_RE.fullmatch(part):
                out.append(html.escape(part, quote=False))
            else:
                self.words.append(normalize(part))
                out.append(f"<w>{html.escape(part, quote=False)}</w>")
        return "".join(out)


def _clean_tree(root: Tag, resolve_img) -> None:
    for c in root.find_all(string=lambda s: isinstance(s, Comment)):
        c.extract()
    for t in root.find_all(list(DROP_TAGS)):
        t.decompose()
    # SVG-wrapped cover images -> plain <img>
    for svg in root.find_all("svg"):
        image = svg.find("image")
        href = image and (image.get("xlink:href") or image.get("href"))
        if href:
            new = BeautifulSoup("", "html.parser").new_tag("img", src=href)
            svg.replace_with(new)
        else:
            svg.decompose()
    for t in list(root.find_all(True)):
        name = t.name.lower()
        if name not in KEEP_TAGS:
            t.unwrap()
            continue
        attrs = {}
        if name == "img":
            src = resolve_img(t.get("src", ""))
            if not src:
                t.decompose()
                continue
            attrs = {"src": src, "alt": t.get("alt", "")}
        t.attrs = attrs


def _render(node: Tag, b: _Builder) -> str:
    parts = []
    for child in node.children:
        if isinstance(child, NavigableString):
            parts.append(b.wrap_text(str(child)))
        elif isinstance(child, Tag):
            if child.name in BLOCK_HEADINGS:
                b.headings.append({"title": " ".join(child.get_text(" ").split()), "word": len(b.words),
                                   "level": int(child.name[1])})
            inner = _render(child, b)
            attrs = "".join(f' {k}="{html.escape(str(v))}"' for k, v in child.attrs.items())
            if child.name in ("br", "hr", "img"):
                parts.append(f"<{child.name}{attrs}>")
            else:
                parts.append(f"<{child.name}{attrs}>{inner}</{child.name}>")
    return "".join(parts)


def _first_heading(root: Tag) -> str:
    for name in BLOCK_HEADINGS:
        h = root.find(name)
        if h:
            text = " ".join(h.get_text(" ").split())
            if text:
                return text[:120]
    return ""


# --------------------------------------------------------------------------- EPUB
def _epub_meta_and_spine(z: zipfile.ZipFile):
    container = ET.fromstring(z.read("META-INF/container.xml"))
    ns = {"c": "urn:oasis:names:tc:opendocument:xmlns:container"}
    opf_path = container.find(".//c:rootfile", ns).get("full-path")
    opf = ET.fromstring(z.read(opf_path))
    opf_dir = posixpath.dirname(opf_path)

    def local(tag):
        return tag.rsplit("}", 1)[-1]

    meta = {"title": "", "author": "", "language": ""}
    manifest, spine, toc_id, nav_href = {}, [], None, None
    cover_id, cover_href = None, None
    calibre = {}                                 # calibre:series, calibre:series_index
    collections, refined = {}, {}                # EPUB 3: belongs-to-collection, and what refines it
    for el in opf.iter():
        name = local(el.tag)
        if name == "title" and not meta["title"]:
            meta["title"] = real(el.text)
        elif name == "creator" and not meta["author"]:
            meta["author"] = real(el.text)
        elif name == "language" and not meta["language"]:
            meta["language"] = (el.text or "").strip()
        elif name == "meta" and el.get("name") == "cover":
            cover_id = el.get("content")
        elif name == "meta" and (el.get("name") or "").startswith("calibre:series"):
            calibre[el.get("name")] = (el.get("content") or "").strip()
        elif name == "meta" and el.get("property") == "belongs-to-collection":
            collections[el.get("id") or ""] = (el.text or "").strip()
        elif name == "meta" and el.get("property") in ("group-position", "collection-type"):
            refined.setdefault((el.get("refines") or "").lstrip("#"), {})[el.get("property")] = (el.text or "").strip()
        elif name == "item":
            href = posixpath.normpath(posixpath.join(opf_dir, unquote(el.get("href", ""))))
            manifest[el.get("id")] = href
            props = (el.get("properties") or "").split()
            if "nav" in props:
                nav_href = href
            if "cover-image" in props:
                cover_href = href
        elif name == "spine":
            toc_id = el.get("toc")
        elif name == "itemref" and el.get("linear", "yes") != "no":
            spine.append(el.get("idref"))
    spine_hrefs = [manifest[i] for i in spine if i in manifest]
    toc_titles = _toc_titles(z, manifest.get(toc_id), nav_href)
    meta["cover_href"] = cover_href or manifest.get(cover_id)
    meta["series"], meta["series_index"] = calibre.get("calibre:series", ""), _number(calibre.get("calibre:series_index"))
    if not meta["series"] and collections:       # a "series" collection if one says so, else the first
        cid = next((c for c in collections if refined.get(c, {}).get("collection-type") == "series"), next(iter(collections)))
        if refined.get(cid, {}).get("collection-type", "series") == "series":
            meta["series"], meta["series_index"] = collections[cid], _number(refined.get(cid, {}).get("group-position"))
    return meta, spine_hrefs, toc_titles


_STAND_INS = {"unknown", "untitled", "unknown author", "unknown title", "no title", "no author", "none", "n/a", "no data"}


def real(text) -> str:
    """A title or an author as written, or "" for what a converter puts when it knows neither
    ("Unknown", "[No data]"): those are not names, and the book has to be named some other way."""
    t = (text or "").strip()
    return "" if t.lower().strip(" []()<>.-_") in _STAND_INS else t


def clean_name(stem: str) -> str:
    """A file's name as a title: "The_Western_Sea" -> "The Western Sea"."""
    t = re.sub(r"[_.]+", " ", stem or "")
    return re.sub(r"\s+", " ", re.sub(r"\s*\(\d{4}\)\s*$", "", t)).strip()


_BLOCK_TAG = re.compile(r"</?(?:p|div|h[1-6]|br|li|blockquote|section|tr)\b[^>]*>", re.I)


def _blocks(page_html: str) -> list[str]:
    """The paragraphs and headings of a reader page, as plain text."""
    out = []
    for part in _BLOCK_TAG.split(page_html or ""):
        t = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", part))).strip()
        if t:
            out.append(t)
    return out


def title_from_pages(chapters: list[dict], name: str) -> str:
    """The title of a book whose own details name none. Its title page, if one of the first pages
    is one: a short page that says what the file is called ("the_western_sea.epub" opening
    on "The Western Sea: A Novel"). Otherwise the file's name, tidied."""
    name = clean_name(name)
    want = [w for w in re.findall(r"[a-z0-9]+", name.lower()) if len(w) > 2 or w.isdigit()]
    for ch in chapters[:4] if want else []:
        blocks = _blocks(ch.get("html", ""))
        text = " ".join(blocks[:2])
        if not blocks or len(" ".join(blocks)) > 300:
            continue
        have = re.findall(r"[a-z0-9]+", text.lower())
        hits = sum(any(h.startswith(w) for h in have) for w in want)
        if hits * 2 >= len(want) and hits >= min(2, len(want)):
            title = blocks[0]
            if len(blocks) > 1 and len(title) + len(blocks[1]) <= 110:  # a subtitle on the next line
                title = title.rstrip(":") + ": " + blocks[1]
            return title[:160]
    return name


_ABOUT_AUTHOR = re.compile(r"^about the author\W*$", re.I)
_NAME_THEN_VERB = re.compile(r"^((?:[A-Z][\w.'\u2019-]*\s+){1,3}[A-Z][\w'\u2019-]+),?\s+(?:is|was|has|lives|writes|grew|holds|spent|began|started)\b")


def author_from_pages(chapters: list[dict]) -> str:
    """The author of a book whose own details name none, from an "About the Author" page that
    begins with the name ("Jane Doe is a novelist..."). "" if there is none."""
    for ch in chapters[:8] + chapters[8:][-4:]:
        blocks = _blocks(ch.get("html", ""))
        for i, b in enumerate(blocks[:3]):
            if _ABOUT_AUTHOR.match(b) and i + 1 < len(blocks):
                m = _NAME_THEN_VERB.match(blocks[i + 1])
                if m:
                    return m.group(1)
    return ""


def _number(text):
    try:
        n = float(text)
        return n if n == n and abs(n) < 1e6 else None
    except (TypeError, ValueError):
        return None


_TITLE_SERIES = re.compile(r"[(\[]\s*([^()\[\]]+?)\s*[,:;–-]?\s*(?:book|bk\.?|vol\.?|volume|part|no\.?|#)\s*#?\s*(\d+(?:\.\d+)?)\s*[)\]]\s*$", re.I)

# ...and "A Parade of Horribles: Dungeon Crawler Carl, Book 8"
_TITLE_SERIES_PLAIN = re.compile(r"(?::|\s[–-])\s*([^:()\[\]]+?)\s*,?\s+(?:book|bk\.?|vol\.?|volume|no\.?|#)\s*#?\s*(\d+(?:\.\d+)?)\s*$", re.I)


def series_of(src: Path | None, title: str = "") -> tuple[str, float | None]:
    """The series a book belongs to and its number in it: from what the EPUB says about itself,
    else from a title written like "The Warrior-Prophet (Prince of Nothing, Book 2)"."""
    if src is not None and src.suffix.lower() == ".epub":
        try:
            with zipfile.ZipFile(src) as z:
                meta, _, _ = _epub_meta_and_spine(z)
            if meta.get("series"):
                return meta["series"], meta.get("series_index")
            title = title or meta.get("title", "")
        except Exception:
            pass
    m = _TITLE_SERIES.search(title or "") or _TITLE_SERIES_PLAIN.search(title or "")
    return (m.group(1).strip(), _number(m.group(2))) if m else ("", None)


def _toc_titles(z, ncx_href, nav_href) -> dict[str, str]:
    """Map spine file -> chapter title from the book's own table of contents."""
    titles: dict[str, str] = {}
    try:
        if nav_href:
            soup = BeautifulSoup(z.read(nav_href), "html.parser")
            nav = soup.find("nav", attrs={"epub:type": "toc"}) or soup.find("nav")
            for a in (nav.find_all("a") if nav else []):
                href = posixpath.normpath(posixpath.join(posixpath.dirname(nav_href),
                                                         unquote(a.get("href", "").split("#")[0])))
                text = " ".join(a.get_text(" ").split())
                if text and href not in titles:
                    titles[href] = text
        elif ncx_href:
            ncx = ET.fromstring(z.read(ncx_href))
            for np in ncx.iter():
                if not np.tag.endswith("navPoint"):
                    continue
                label = next((e.text for e in np.iter() if e.tag.endswith("text")), "")
                content = next((e for e in np.iter() if e.tag.endswith("content")), None)
                if content is None:
                    continue
                href = posixpath.normpath(posixpath.join(posixpath.dirname(ncx_href),
                                                         unquote(content.get("src", "").split("#")[0])))
                if label and href not in titles:
                    titles[href] = " ".join(label.split())
    except Exception:
        pass
    return titles


def parse_epub(path: Path, res_dir: Path, res_url: str) -> dict:
    b = _Builder()
    res_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path) as z:
        meta, spine, toc_titles = _epub_meta_and_spine(z)
        names = set(z.namelist())
        cover = meta.pop("cover_href", None)
        meta["cover"] = ""
        if cover in names and posixpath.splitext(cover)[1].lower() in (".jpg", ".jpeg", ".png", ".webp", ".gif"):
            name = "cover" + posixpath.splitext(cover)[1].lower()
            (res_dir / name).write_bytes(z.read(cover))
            meta["cover"] = name
        for href in spine:
            if href not in names:
                continue
            doc_dir = posixpath.dirname(href)

            def resolve_img(src, doc_dir=doc_dir):
                if not src or src.startswith(("http:", "https:", "data:")):
                    return src if src.startswith("data:") else ""
                full = posixpath.normpath(posixpath.join(doc_dir, unquote(src)))
                if full not in names:
                    return ""
                safe = re.sub(r"[^\w.\-]", "_", full)
                target = res_dir / safe
                if not target.exists():
                    target.write_bytes(z.read(full))
                return f"{res_url}/{safe}"

            soup = BeautifulSoup(z.read(href), "html.parser")
            body = soup.body or soup
            _clean_tree(body, resolve_img)
            title = toc_titles.get(href) or _first_heading(body)
            start = len(b.words)
            body_html = _render(body, b)
            b.add_chapter(title, body_html, start)
    return {"meta": meta, "chapters": b.chapters, "words": b.words, "toc": b.toc}


# --------------------------------------------------------------------------- TXT
CHAPTER_LINE_RE = re.compile(r"^\s*(chapter|part|book|prologue|epilogue)\b.{0,80}$", re.I)


def parse_txt(path: Path) -> dict:
    raw = path.read_bytes()
    for enc in ("utf-8-sig", "cp1252", "latin-1"):
        try:
            text = raw.decode(enc)
            break
        except UnicodeDecodeError:
            continue
    text = text.replace("\r\n", "\n")
    paragraphs = [p.strip() for p in re.split(r"\n\s*\n", text) if p.strip()]
    b = _Builder()
    cur_title, cur_parts, start = "", [], 0
    for para in paragraphs:
        one_line = " ".join(para.split())
        if CHAPTER_LINE_RE.match(one_line) and cur_parts:
            b.add_chapter(cur_title, "".join(cur_parts), start)
            cur_title, cur_parts, start = "", [], len(b.words)
        if CHAPTER_LINE_RE.match(one_line):
            cur_title = one_line
            cur_parts.append(f"<h2>{b.wrap_text(one_line)}</h2>")
        else:
            cur_parts.append(f"<p>{b.wrap_text(one_line)}</p>")
    b.add_chapter(cur_title, "".join(cur_parts), start)
    return {"meta": {"title": path.stem, "author": "", "language": "", "cover": ""},
            "chapters": b.chapters, "words": b.words, "toc": b.toc}


def parse_book(path: Path, res_dir: Path, res_url: str) -> dict:
    if path.suffix.lower() == ".epub":
        return parse_epub(path, res_dir, res_url)
    return parse_txt(path)
