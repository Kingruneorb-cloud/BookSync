"""Write what the PC's EPUB parser produces, for the phone parser's test to compare against.

Usage:  python tests/dump_parser_cases.py <out dir> <book.epub> [more.epub ...]
Then:   set BOOKSYNC_PARSER_CASES=<out dir>  and run the Android unit tests (EpubParserTest).
"""
import shutil
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from app import books  # noqa: E402

out = Path(sys.argv[1])
for n, src in enumerate(sys.argv[2:]):
    case = out / f"case{n}"
    shutil.rmtree(case, ignore_errors=True)
    (case / "chapters").mkdir(parents=True)
    shutil.copy(src, case / "book.epub")
    parsed = books.parse_book(case / "book.epub", case / "res", "res")
    w = lambda name, lines: (case / name).write_text("".join(x + "\n" for x in lines), "utf-8", newline="\n")  # noqa: E731
    w("words.txt", parsed["words"])
    w("chapters.tsv", [f"{c['title']}\t{c['start']}\t{c['end']}" for c in parsed["chapters"]])
    w("toc.tsv", [f"{t['title']}\t{t['word']}\t{t['level']}" for t in parsed["toc"]])
    w("meta.txt", [parsed["meta"]["title"], parsed["meta"]["author"], parsed["meta"].get("cover", "")])
    for i, c in enumerate(parsed["chapters"]):
        (case / "chapters" / f"{i:04d}.html").write_text(c["html"], "utf-8", newline="")
    print(case.name, Path(src).name, len(parsed["words"]), "words", len(parsed["chapters"]), "chapters")
