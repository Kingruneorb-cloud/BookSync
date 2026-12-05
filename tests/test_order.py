"""Audio files given in the wrong order must be put back in book order from their speech."""
import random, sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from app.order import order_tracks, spoken_chapter

random.seed(3)
vocab = [f"w{i}" for i in range(4000)]
weights = [1 / (i + 1) for i in range(len(vocab))]
chapters = [random.choices(vocab, weights, k=1500) for _ in range(12)]
book = [w for ch in chapters for w in ch]

def said(i, ch, numbered=True):
    head = ["Chapter", f"{i + 1}."] if numbered else []
    return head + [w if random.random() > .08 else random.choice(vocab) for w in ch]

true_order = ["intro"] + list(range(12)) + ["credits"]
files = {"intro": ["This", "is", "a", "test", "production."], "credits": ["Thank", "you", "for", "listening."]}
for i, ch in enumerate(chapters):
    files[i] = said(i, ch)

# 1) shuffled chapters, intro first and credits last by name
shuffled = ["intro"] + random.sample(range(12), 12) + ["credits"]
res = order_tracks(book, [files[k] for k in shuffled])
got = [shuffled[i] for i in res["order"]]
print("text order:", got, "moved", res["moved"])
assert got[0] == "intro" and got[1:13] == list(range(12)), got

# 2) ebook text doesn't match at all (other edition): fall back to the spoken numbers
res = order_tracks([f"x{i}" for i in range(5000)], [files[k] for k in shuffled])
got = [shuffled[i] for i in res["order"]]
print("spoken order:", got)
assert got[1:13] == list(range(12)), got

for words, want in [(["Chapter", "41."], 41), (["chapter", "forty-one"], 41), (["Chapter", "One", "Hundred", "and", "Two"], 102),
                    (["Part", "Three"], 3), (["Chapter", "XIV"], 14), (["Prologue."], 0), (["Chapter", "Twelve.", "One", "day"], 12)]:
    got = spoken_chapter(words)
    assert got and got[1] == want, (words, got)
assert spoken_chapter(["It", "was", "a", "dark", "night"]) is None
print("ok")
