"""Validate and summarize a complete bench3 CSV, without Windows APIs, HBKs or JVMs."""

import argparse
import csv
from decimal import Decimal
from itertools import combinations, permutations
from pathlib import Path
import re
from statistics import median
import sys


STRATEGIES = ("linked", "prelink", "flat")
MODES = ("parse", "miss", "hit")
COUNTS = {"smoke": 1, "full": 6}
BUILD = {"linked": "v1b-value", "prelink": "v1b-value", "flat": "original-record"}
TIMED = ("parseMs", "bindMs", "parseBindMs", "encodeMs", "writeMs", "encodeWriteMs",
         "readMs", "decodeMs", "readDecodeMs")
MEMORY = ("peakWorkingSetBytes", "heapUsedBytes", "heapCommittedBytes", "heapMaxBytes")
FIELDS = ("profile", "sample", "mode", "block", "position", "strategy", "model", "pid",
          "provider", "hbkBeforeSha256", "hbkAfterSha256", "hbkParserEntries",
          "imageSha256", "imageBytes", "totalMs", *TIMED, "imageShaExcludedMs",
          "javaProcessWallMs", *MEMORY)
SHA = re.compile(r"[a-f0-9]{64}")


def need(condition, reason):
    if not condition:
        raise ValueError(reason)


def schedule(profile):
    for mode in MODES:
        for block, order in enumerate(tuple(permutations(STRATEGIES))[:COUNTS[profile]], 1):
            for position, strategy in enumerate(order, 1):
                yield mode, block, position, strategy


def timed_phases(mode, strategy):
    if mode == "hit":
        if strategy == "flat":
            return ("readDecodeMs",)
        return ("readMs", "decodeMs", "bindMs") if strategy == "prelink" else ("readMs", "decodeMs")
    parse = ("parseBindMs",) if strategy == "flat" else ("parseMs", "bindMs")
    if mode == "miss":
        return parse + (("encodeWriteMs",) if strategy == "flat" else ("encodeMs", "writeMs"))
    return parse


def millis(text):
    need(re.fullmatch(r"(?:0|[1-9][0-9]{0,8})\.[0-9]{6}", text), f"Invalid milliseconds: {text!r}")
    value = Decimal(text)
    need(value > 0, "Nonpositive milliseconds")
    return value


def positive_int(text):
    need(re.fullmatch(r"[1-9][0-9]{0,19}", text), f"Invalid positive integer: {text!r}")
    return int(text)


def validate(file, profile):
    rows = []
    seen_pids, hit_images = set(), {}
    with file.open(encoding="utf-8", newline="") as stream:
        reader = csv.reader(stream, strict=True)
        need(next(reader, None) == list(FIELDS), "Wrong CSV header")
        for i, slot in enumerate(schedule(profile), 1):
            mode, block, pos, strategy = slot
            sample = f"{i:03}-{mode}-{strategy}"
            fields = next(reader, None)
            need(fields is not None, f"Incomplete {profile} CSV: missing slot {sample}")
            try:
                row = dict(zip(FIELDS, fields, strict=True))
                need([row[k] for k in ("profile", "sample", "mode", "block", "position", "strategy", "model")]
                     == [profile, sample, mode, str(block), str(pos), strategy, BUILD[strategy]],
                     "Unexpected scheduling slot")
                pid = positive_int(row["pid"])
                need(pid not in seen_pids, "Duplicate JVM PID")
                seen_pids.add(pid)
                hbk = row["hbkBeforeSha256"]
                need(SHA.fullmatch(hbk) and row["hbkAfterSha256"] == hbk
                     and (not rows or rows[0]["hbkBeforeSha256"] == hbk), "Inconsistent HBK set SHA")
                provider = row["provider"]
                need(re.fullmatch(r"[1-9][0-9]*,[1-9][0-9]*,[1-9][0-9]*,true", provider)
                     and (not rows or rows[0]["provider"] == provider), "Inconsistent provider shape")
                entries = "0" if mode == "hit" else "unmeasured" if strategy == "flat" else "4"
                need(row["hbkParserEntries"] == entries, "Invalid HBK parser evidence")
                phase_names = timed_phases(mode, strategy)
                expected = {*phase_names, "totalMs", "javaProcessWallMs"}
                if mode == "hit":
                    expected.add("imageShaExcludedMs")
                metrics = {k: millis(row[k]) for k in expected}
                need(all(not row[k] for k in (*TIMED, "imageShaExcludedMs") if k not in expected),
                     "Unexpected phase")
                need(metrics["totalMs"] == sum(metrics[k] for k in phase_names), "Total differs from phase sum")
                need(metrics["javaProcessWallMs"] >= metrics["totalMs"] + metrics.get("imageShaExcludedMs", 0),
                     "Process wall time is shorter than in-process phases")
                peak, used, committed, maximum = (positive_int(row[k]) for k in MEMORY)
                need(0 < used <= committed <= maximum == 1024**3, "Invalid heap accounting")
                metrics.update(zip(MEMORY, (peak, used, committed, maximum), strict=True))
                if mode == "parse":
                    need(not row["imageSha256"] and not row["imageBytes"], "Parse must not have a snapshot")
                else:
                    size = positive_int(row["imageBytes"])
                    digest = row["imageSha256"]
                    need(SHA.fullmatch(digest) and size <= (256 if strategy == "flat" else 128) * 1024**2,
                         "Invalid image size/SHA")
                    metrics["imageBytes"] = size
                    if mode == "hit":
                        need(hit_images.setdefault(strategy, (size, digest)) == (size, digest),
                             "Hit image changed across blocks")
                # Comparable work, not a fictional split of the stock or path-based APIs.
                if mode != "hit":
                    metrics["buildRootsMs"] = (metrics["parseBindMs"] if strategy == "flat"
                                               else metrics["parseMs"] + metrics["bindMs"])
                if mode == "miss":
                    metrics["persistImageMs"] = (metrics["encodeWriteMs"] if strategy == "flat"
                                                  else metrics["encodeMs"] + metrics["writeMs"])
                rows.append(dict(mode=mode, block=block, position=pos, strategy=strategy,
                                 hbkBeforeSha256=hbk, provider=provider, metrics=metrics))
            except ValueError as error:
                raise ValueError(f"{sample}: {error}") from error
        need(next(reader, None) is None, f"Extra rows in {profile} CSV")
    return rows


def stats(values):
    return dict(n=len(values), median=median(map(Decimal, values)), min=min(values), max=max(values))


def write(path, rows):
    with path.open("x", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)


def summarize_csv(samples, profile, out):
    """Write nothing unless the entire input passed the selected 9- or 54-row protocol."""
    rows = validate(samples, profile)
    summary, deltas, pairs = [], [], []
    for mode in MODES:
        group = [r for r in rows if r["mode"] == mode]
        per_strategy = {s: [r for r in group if r["strategy"] == s] for s in STRATEGIES}
        for s, sample in per_strategy.items():
            for metric in sorted(sample[0]["metrics"]):
                summary.append(dict(mode=mode, strategy=s, metric=metric,
                                    **stats([r["metrics"][metric] for r in sample])))
        for a, b in combinations(STRATEGIES, 2):
            left, right = per_strategy[a], per_strategy[b]
            common = left[0]["metrics"].keys() & right[0]["metrics"].keys()
            for metric in sorted(common):
                changes, percents = [], []
                for first, second in zip(left, right, strict=True):
                    x, y = first["metrics"][metric], second["metrics"][metric]
                    delta = y - x
                    pct = Decimal(delta) * 100 / Decimal(x)
                    changes.append(delta)
                    percents.append(pct)
                    deltas.append(dict(mode=mode, block=first["block"], metric=metric, a=a, b=b,
                                       aPosition=first["position"], bPosition=second["position"],
                                       aValue=x, bValue=y, deltaBMinusA=delta,
                                       pctOfA=f"{pct:.9f}"))
                for unit, vals in (("deltaBMinusA", changes), ("pctOfA", percents)):
                    pairs.append(dict(mode=mode, metric=metric, a=a, b=b, unit=unit, **stats(vals)))
    out.mkdir()
    write(out / "summary.csv", summary)
    write(out / "block-deltas.csv", deltas)
    write(out / "pair-summary.csv", pairs)
    return len(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__, epilog=(
        "Deltas are B - A; percents are 100*(B - A)/A. Raw phases are compared only "
        "where both exist. buildRootsMs and persistImageMs normalize aggregate work; hit total "
        "covers loading complete roots. No observations are dropped. Metrics are ms or bytes."))
    parser.add_argument("profile", choices=COUNTS)
    parser.add_argument("samples", type=Path)
    parser.add_argument("--out", type=Path, required=True, help="new directory for the three summaries")
    args = parser.parse_args()
    try:
        count = summarize_csv(args.samples, args.profile, args.out)
    except (OSError, ValueError, csv.Error) as error:
        print(f"summarize3: {error}", file=sys.stderr)
        return 1
    print(f"Validated {count} samples ({args.profile}).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
