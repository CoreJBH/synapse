#!/usr/bin/env python3
"""ParaKQC -> parakqc_dev.tsv / parakqc_test.tsv (500 groups of 10 each, fixed shuffle)."""
import pathlib
import random
import sys

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
rows = [l.split("\t")[2].strip() for l in src.read_text(encoding="utf-8").splitlines() if l.strip()]
assert len(rows) == 10000, f"expected 10,000 sentences, got {len(rows)}"
groups = [rows[i:i + 10] for i in range(0, 10000, 10)]
random.Random(20261225).shuffle(groups)
for name, part in (("dev", groups[:500]), ("test", groups[500:])):
    (out / f"parakqc_{name}.tsv").write_text("".join("\t".join(g) + "\n" for g in part), encoding="utf-8")
