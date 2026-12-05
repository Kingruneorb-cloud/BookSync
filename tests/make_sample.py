"""Build a tiny test book: an EPUB plus a 2-track "audiobook" spoken by Windows' built-in voice.

The audio deliberately differs from the book like real audiobooks do: it has a
narrator intro that is not in the book, and it skips the book's copyright page.
Usage:  python tests/make_sample.py  ->  writes sample/
"""
import subprocess
import zipfile
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "sample"

FRONT = "Copyright 2026 by the author. All rights reserved. No part of this book may be reproduced without permission. First edition."
CH1 = ("Chapter One. The Lighthouse Keeper",
       """Mara had kept the lighthouse on Gull Rock for eleven winters, and in all that time she had never once seen a ship come in from the west.
The western sea was empty water, grey and endless, and the old charts marked it with a single word that nobody could translate.
Every evening she climbed the one hundred and twelve steps to the lamp room, trimmed the wick, polished the great lens, and watched the light swing out across the waves.
On the night the stranger arrived, the wind had dropped to nothing and the fog lay so thick on the water that the beam seemed to end a few yards from the glass.
She heard the boat before she saw it: a slow knocking of oars, patient and steady, like someone tapping a pencil on a desk while they think.
Then a lantern appeared below the rocks, small and yellow, and a voice called up to her in a language she had only ever seen written on those old charts.""")
CH2 = ("Chapter Two. The Map",
       """The stranger was a tall woman in a coat of oiled canvas, and she carried a leather tube under one arm as carefully as if it held a sleeping child.
Mara gave her bread and hot tea by the stove, and for a long while neither of them said anything at all.
At last the woman opened the tube and unrolled a map across the kitchen table, weighing the corners down with Mara's salt cellar, two candlesticks and a tin of buttons.
It showed Gull Rock, the harbour town and the long curve of the northern cliffs, all exactly right, down to the crooked chimney of the baker's shop.
But beyond the rock, where Mara's own charts showed nothing but empty water, this map showed a coastline: bays and rivers, forests and roads, and a city drawn in tiny careful towers.
The stranger put one finger on the city, then pointed at the lighthouse lamp above their heads, and smiled as though everything had now been explained.""")
INTRO = "This is a Book Sync test recording. The Western Sea, a short story, read by the computer."


def xhtml(title, body):
    paras = "".join(f"<p>{p}</p>" for p in body.split("\n"))
    return f"""<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>{title}</title></head>
<body><h1>{title}</h1>{paras}</body></html>"""


def make_epub(path):
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
        z.writestr("META-INF/container.xml", """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
        z.writestr("OEBPS/content.opf", """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>The Western Sea</dc:title><dc:creator>Test Author</dc:creator><dc:language>en</dc:language><dc:identifier id="id">test</dc:identifier></metadata>
<manifest><item id="front" href="front.xhtml" media-type="application/xhtml+xml"/><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/><item id="c2" href="c2.xhtml" media-type="application/xhtml+xml"/></manifest>
<spine><itemref idref="front"/><itemref idref="c1"/><itemref idref="c2"/></spine></package>""")
        z.writestr("OEBPS/front.xhtml", xhtml("Copyright", FRONT))
        z.writestr("OEBPS/c1.xhtml", xhtml(*CH1))
        z.writestr("OEBPS/c2.xhtml", xhtml(*CH2))


def speak(text, wav):
    txt = wav.with_suffix(".txt")
    txt.write_text(text, "utf-8")
    ps = ("Add-Type -AssemblyName System.Speech; $s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
          f"$s.Rate = 1; $s.SetOutputToWaveFile('{wav}'); $s.Speak([IO.File]::ReadAllText('{txt}')); $s.Dispose()")
    subprocess.run(["powershell", "-NoProfile", "-Command", ps], check=True)
    txt.unlink()


if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    make_epub(OUT / "the-western-sea.epub")
    audio = OUT / "audio"
    audio.mkdir(exist_ok=True)
    speak(INTRO + " " + CH1[0] + ". " + CH1[1].replace("\n", " "), audio / "01 - Chapter One.wav")
    speak(CH2[0] + ". " + CH2[1].replace("\n", " "), audio / "02 - Chapter Two.wav")
    print("wrote", OUT)
