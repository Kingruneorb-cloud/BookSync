"""Stress-test the aligner with a fake 'Whisper transcript' full of errors."""
import random, sys, time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from app.align import align

random.seed(1)
vocab = [f"w{i}" for i in range(6000)]
weights = [1 / (i + 1) for i in range(len(vocab))]          # Zipf-like: lots of "the", "and"...
book = random.choices(vocab, weights, k=120_000)            # ~ a 120k-word novel
para = book[5000:5300]; book[60000:60300] = para            # a repeated passage
front = 800                                                  # front matter not narrated

trans, true_t, t = [], {}, 0.0
for _ in range(150):                                         # narrator intro not in book
    trans.append({"w": random.choice(vocab), "s": t, "e": t + .3}); t += .35
for i, w in enumerate(book):
    if i < front: continue
    true_t[i] = t
    r = random.random()
    if r < .03: t += .35; continue                           # word dropped
    if r < .08: w = random.choice(vocab)                     # misheard
    trans.append({"w": w, "s": t, "e": t + .3}); t += .35
    if random.random() < .02:                                # extra word
        trans.append({"w": random.choice(vocab), "s": t, "e": t + .3}); t += .35

t0 = time.time()
res = align(book, trans)
el = time.time() - t0
errs = [abs(res["times"][i] - tt) for i, tt in true_t.items() if res["times"][i] is not None]
within = sum(e < 1.0 for e in errs) / len(true_t)
print(f"aligned in {el:.1f}s; coverage {res['coverage']:.3f}; first={res['first']} (expect ~{front})")
print(f"words within 1s of truth: {within:.4f}; max error {max(errs):.1f}s")
assert within > 0.99, within
assert abs(res["first"] - front) < 5
