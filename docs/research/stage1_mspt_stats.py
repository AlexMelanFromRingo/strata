"""Stage-1 MSPT benchmark statistics (Task 14).

Reads the runs.tsv written by BenchDriver (strata-live-tests, `bench --args="mspt ..."`), pairs the two runs of each
pair and evaluates them with the isocore methodology (evaluate() below, taken over from that project's
scripts/bench_stats.py: paired Wilcoxon, bootstrap CI of the median ratio, 3 % practical floor, at least 20 pairs).

evaluate() answers "is B faster than A"; a storage layer must not be slower, so every metric is evaluated both ways:
  faster: evaluate(vanilla, strata)  -> passes if Strata is significantly and practically faster
  slower: evaluate(strata, vanilla)  -> passes if vanilla is significantly and practically faster (a regression)
ratio = vanilla / strata (> 1: Strata faster). For an A/A series (aa) the two slots are vanilla-a and vanilla-b;
for any other pair of variants, A is the first in sorted order.

Besides the per-tick metrics, two per-run totals (R19): busy_s = mean tick x ticks, the main thread's busy time for
the whole pregen (the same work in every run, so this is the cost per chunk), and ticks. A storage that makes the
pregen faster finishes in fewer ticks and so packs more chunks into each: its per-tick metrics rise although busy_s
does not. With a rated pregen (debug pregen ... rate <n>) every run gets the same work per tick.

busy_short_s (fix round 1): busy_s without the ticks of >= 100 ms. A few seconds into a pregen Paper reports an
occasional 0.3-0.6 s tick in about a third of the runs, with and without Strata, during which the server thread mostly
waits (JFR); it adds +-10 % noise to busy_s and mspt_mean. runs.tsv files written since fix round 1 count those ticks
(long_ticks, long_ticks_ms); for older ones they are reconstructed from mspt_max, which is exact as long as a run has at
most one tick over 100 ms (true of every per-tick file kept from those series).

usage: python3 stage1_mspt_stats.py <runs.tsv> [<runs.tsv> ...]   (needs numpy and scipy)
"""
from __future__ import annotations

import csv
import sys
from collections import defaultdict

import numpy as np
from scipy.stats import wilcoxon

ALPHA = 0.05
PRACTICAL_FLOOR = 0.03
MIN_PAIRS = 20

METRICS = ["pregen_s", "mspt_mean", "mspt_p50", "mspt_p95", "mspt_p99", "busy_s", "busy_short_s", "ticks"]
LONG_TICK_MS = 100.0


def evaluate(a, b):
    """Is b faster than a? Paired times, lower is faster; ratio = a / b. Passes if the paired Wilcoxon test is
    significant, the bootstrap CI of the median ratio lies above 1, and the median ratio is at least 1.03."""
    if len(a) < MIN_PAIRS:
        return {"reason": f"need >={MIN_PAIRS} pairs, got {len(a)}"}
    if np.any(b <= 0):
        raise ValueError("times must be > 0")
    ratios = a / b
    median = float(np.median(ratios))
    p = 1.0 if np.allclose(a - b, 0) else float(wilcoxon(a, b).pvalue)
    picks = np.random.default_rng(0).integers(0, len(ratios), size=(10000, len(ratios)))
    medians = np.median(ratios[picks], axis=1)
    low, high = float(np.quantile(medians, ALPHA / 2)), float(np.quantile(medians, 1 - ALPHA / 2))
    passes = p < ALPHA and low > 1.0 and median >= 1.0 + PRACTICAL_FLOOR
    return {"passes": passes, "median_ratio": median, "p_value": p, "ci_low": low, "ci_high": high}


def load(path):
    pairs = defaultdict(dict)
    with open(path, newline="") as f:
        for row in csv.DictReader(f, delimiter="\t"):
            row["busy_s"] = float(row["mspt_mean"]) * int(row["ticks"]) / 1000
            if row.get("long_ticks_ms") not in (None, ""):
                long_ms = float(row["long_ticks_ms"])
            else:
                long_ms = float(row["mspt_max"]) if float(row["mspt_max"]) >= LONG_TICK_MS else 0.0
            row["busy_short_s"] = row["busy_s"] - long_ms / 1000
            pairs[int(row["pair"])][row["variant"]] = row
    return pairs


def main():
    for path in sys.argv[1:]:
        pairs = load(path)
        variants = sorted({v for p in pairs.values() for v in p})
        a, b = ("vanilla", "strata") if {"vanilla", "strata"} <= set(variants) else (variants[0], variants[1])
        complete = [p for p in sorted(pairs) if a in pairs[p] and b in pairs[p]]
        print(f"== {path}: {len(complete)} complete pairs, A={a}, B={b}")
        print("metric\tA_median\tB_median\tratio_A/B\tCI95\tp(Wilcoxon)\tB_faster\tB_slower")
        for metric in METRICS:
            va = np.array([float(pairs[p][a][metric]) for p in complete])
            vb = np.array([float(pairs[p][b][metric]) for p in complete])
            faster = evaluate(va, vb)
            slower = evaluate(vb, va)
            if "median_ratio" not in faster:
                print(f"{metric}\t{faster.get('reason')}")
                continue
            print(f"{metric}\t{np.median(va):.3f}\t{np.median(vb):.3f}\t{faster['median_ratio']:.4f}"
                  f"\t[{faster['ci_low']:.4f}, {faster['ci_high']:.4f}]\t{faster['p_value']:.3g}"
                  f"\t{faster['passes']}\t{slower['passes']}")
        # the order within a pair alternates; show whether the slot (first/second run) matters
        first = [float(pairs[p][a]["pregen_s"]) / float(pairs[p][b]["pregen_s"]) for p in complete if p % 2 == 0]
        second = [float(pairs[p][a]["pregen_s"]) / float(pairs[p][b]["pregen_s"]) for p in complete if p % 2 == 1]
        if first and second:
            print(f"pregen ratio A/B by order: A first {np.median(first):.4f} (n={len(first)}),"
                  f" B first {np.median(second):.4f} (n={len(second)})")


if __name__ == "__main__":
    main()
