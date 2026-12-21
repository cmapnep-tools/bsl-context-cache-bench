#!/usr/bin/env python3
"""Recompute published bsl-context-cache-bench summary from results.csv (stdlib only, offline).

Input is validated as a complete ordered 3 modes x 6 pairs x 2 strategies grid.
On any validation error the script prints nothing to stdout and exits nonzero.
"""
from pathlib import Path
import csv
import math
import re
import statistics
import sys

COLUMNS = [
    "mode", "strategy", "pair", "first",
    "parseMs", "bindMs", "totalMs", "javaProcessWallMs",
    "peakWorkingSetBytes", "heapUsedBytes", "heapCommittedBytes",
    "encodeMs", "writeMs", "imageBytes",
    "readMs", "imageShaExcludedMs", "decodeMs",
]
MODES = ("parse", "miss", "hit")
STRATEGIES = ("linked", "prelink")
NUMERIC = COLUMNS[4:]
COMMON_MANDATORY = {
    "totalMs", "javaProcessWallMs",
    "peakWorkingSetBytes", "heapUsedBytes", "heapCommittedBytes",
}
IMAGE_MODES = {"miss", "hit"}
PHASES = {
    "parse": {"parseMs": True, "bindMs": True, "encodeMs": False, "writeMs": False,
              "readMs": False, "imageShaExcludedMs": False, "decodeMs": False},
    "miss": {"parseMs": True, "bindMs": True, "encodeMs": True, "writeMs": True,
             "readMs": False, "imageShaExcludedMs": False, "decodeMs": False},
    "hit": {"parseMs": False, "bindMs": None, "encodeMs": False, "writeMs": False,
            "readMs": True, "imageShaExcludedMs": True, "decodeMs": True},
}
MIB = 2 ** 20
BYTE_COLUMNS = {"peakWorkingSetBytes", "heapUsedBytes", "heapCommittedBytes", "imageBytes"}
INTEGER_RE = re.compile(r"[1-9][0-9]*\Z")
TIME_RE = re.compile(r"(?:0|[1-9][0-9]*)\.[0-9]+\Z")


class ValidationError(Exception):
    pass


def parse_number(text, column, line):
    if column in BYTE_COLUMNS:
        if not INTEGER_RE.fullmatch(text):
            raise ValidationError(f"line {line}: {column} is not a positive integer")
        value = int(text)
    else:
        if not TIME_RE.fullmatch(text):
            raise ValidationError(f"line {line}: {column} is not a positive decimal time")
        value = float(text)
        if not math.isfinite(value):
            raise ValidationError(f"line {line}: non-finite {column}")
        if value <= 0:
            raise ValidationError(f"line {line}: non-positive {column}")
    return value


def time_ns(text, column, line):
    whole, fraction = text.split(".")
    fraction = fraction.rstrip("0")
    if len(fraction) > 6:
        raise ValidationError(f"line {line}: {column} is not a whole number of nanoseconds")
    return int(whole) * 1_000_000 + int(fraction.ljust(6, "0"))


def load(path):
    with path.open(newline="", encoding="ascii") as handle:
        reader = csv.reader(handle, strict=True)
        try:
            header = next(reader)
        except StopIteration:
            raise ValidationError("empty file")
        if header != COLUMNS:
            raise ValidationError("header does not match the strict whitelist")
        lines = list(reader)
    if len(lines) != 36:
        raise ValidationError(f"expected 36 rows, got {len(lines)}")
    rows = []
    expected = []
    for mode in MODES:
        for pair in range(1, 7):
            first = "linked" if pair % 2 else "prelink"
            second = "prelink" if first == "linked" else "linked"
            for strategy in (first, second):
                expected.append((mode, str(pair), strategy, first))
    for index, (line, expect) in enumerate(zip(lines, expected), start=2):
        if len(line) != len(COLUMNS):
            raise ValidationError(f"line {line}: wrong column count")
        raw = dict(zip(COLUMNS, line))
        if (raw["mode"], raw["pair"], raw["strategy"], raw["first"]) != expect:
            raise ValidationError(
                f"line {line}: expected {expect}, got "
                f"{(raw['mode'], raw['pair'], raw['strategy'], raw['first'])}")
        values = {}
        for column in NUMERIC:
            if column in COMMON_MANDATORY:
                required = True
            elif column == "imageBytes":
                required = raw["mode"] in IMAGE_MODES
            elif column in PHASES[raw["mode"]]:
                flag = PHASES[raw["mode"]][column]
                if flag is None:  # hit bindMs exists only for prelink
                    required = raw["strategy"] == "prelink"
                else:
                    required = flag
            else:
                required = False
            if raw[column] == "":
                if required:
                    raise ValidationError(f"line {line}: missing {column}")
                values[column] = None
            else:
                if not required:
                    if column == "imageBytes" or column in PHASES[raw["mode"]]:
                        raise ValidationError(f"line {line}: unexpected {column}")
                values[column] = parse_number(raw[column], column, line)
        if values["heapUsedBytes"] > values["heapCommittedBytes"]:
            raise ValidationError(f"line {line}: heapUsedBytes exceeds heapCommittedBytes")
        phase_sum_ns = sum(time_ns(raw[column], column, line)
                           for column in PHASES[raw["mode"]]
                           if column != "imageShaExcludedMs" and values[column] is not None)
        if time_ns(raw["totalMs"], "totalMs", line) != phase_sum_ns:
            raise ValidationError(f"line {line}: totalMs does not match phase sum")
        rows.append({"mode": raw["mode"], "strategy": raw["strategy"],
                     "pair": int(raw["pair"]), **values})
    return rows


def median_range(values):
    return statistics.median(values), min(values), max(values)


def fmt(value, digits=1, sign=False):
    if value is None:
        return "none"
    if not math.isfinite(value):
        raise ValidationError("non-finite result")
    return f"{value:+.{digits}f}" if sign else f"{value:.{digits}f}"


def summarize(rows):
    out = [f"bsl-context-cache-bench numeric summary: {len(rows)} rows (3 modes x 6 pairs x 2 strategies)"]
    total_pct = {}
    for mode in MODES:
        selected = [row for row in rows if row["mode"] == mode]
        out.append(f"[{mode}]")
        by_strategy = {name: [row for row in selected if row["strategy"] == name]
                       for name in STRATEGIES}
        linked_total = {row["pair"]: row["totalMs"] for row in by_strategy["linked"]}
        prelink_total = {row["pair"]: row["totalMs"] for row in by_strategy["prelink"]}
        deltas = [prelink_total[pair] - linked_total[pair] for pair in range(1, 7)]
        pcts = [(prelink_total[pair] - linked_total[pair]) / linked_total[pair] * 100
                for pair in range(1, 7)]
        total_pct[mode] = statistics.median(pcts)
        d_med, d_min, d_max = median_range(deltas)
        p_med = statistics.median(pcts)
        for column, label, digits, unit in (
                ("totalMs", "totalMs", 1, "ms"),
                ("peakWorkingSetBytes", "peakWorkingSetMiB", 1, "MiB"),
                ("heapUsedBytes", "heapUsedMiB", 2, "MiB"),
                ("imageBytes", "imageBytes", 0, "B")):
            scale = MIB if column in ("peakWorkingSetBytes", "heapUsedBytes") else 1
            parts = []
            for strategy in STRATEGIES:
                vals = [row[column] / scale for row in by_strategy[strategy]
                        if row[column] is not None]
                if vals:
                    med, low, high = median_range(vals)
                    parts.append(f"{strategy} {fmt(med, digits)} {unit} "
                                 f"[{fmt(low, digits)}; {fmt(high, digits)}]")
                else:
                    parts.append(f"{strategy} none")
            out.append(f"  {label}: " + "  ".join(parts))
        out.append(f"  paired totalMs delta median {fmt(d_med, 1, True)} ms "
                   f"[{fmt(d_min, 1, True)}; {fmt(d_max, 1, True)}]; "
                   f"paired pct median {fmt(p_med, 1, True)}%")
        for column in ("parseMs", "bindMs", "encodeMs", "writeMs",
                       "readMs", "imageShaExcludedMs", "decodeMs"):
            parts = []
            for strategy in STRATEGIES:
                vals = [row[column] for row in by_strategy[strategy] if row[column] is not None]
                parts.append(f"{strategy} {fmt(statistics.median(vals), 1) if vals else 'none'}")
            out.append(f"  phase {column}: " + " / ".join(parts) + " ms")
        size_linked = [row["imageBytes"] for row in by_strategy["linked"]
                       if row["imageBytes"] is not None]
        size_prelink = [row["imageBytes"] for row in by_strategy["prelink"]
                        if row["imageBytes"] is not None]
        if size_linked and size_prelink:
            size_linked = statistics.median(size_linked)
            size_prelink = statistics.median(size_prelink)
            size_delta = size_prelink - size_linked
            size_pct = size_delta / size_linked * 100
            out.append(f"  size: linked {fmt(size_linked, 0)} B, prelink {fmt(size_prelink, 0)} B, "
                       f"delta {fmt(size_delta, 0, True)} B ({fmt(size_pct, 2, True)}%)")
    out.append("paired pct median by mode: " +
               " ".join(f"{mode} {fmt(total_pct[mode], 1, True)}%" for mode in MODES))
    return "\n".join(out)


def main(argv):
    if len(argv) > 2:
        print("usage: summarize.py [results.csv]", file=sys.stderr)
        return 2
    path = Path(argv[1]) if len(argv) == 2 else Path(__file__).with_name("results.csv")
    try:
        rows = load(path)
    except (OSError, UnicodeError, csv.Error, ValidationError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 1
    print(summarize(rows))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
