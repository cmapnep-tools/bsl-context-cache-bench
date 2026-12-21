"""V1b paired benchmark: one @Value model build, same bind, Windows.

Runs a fresh-JVM protocol over six pinned 8.3.27.2342 HBK files and writes
local run artifacts (samples.csv, summaries, logs and snapshots) to --out.
Strictly offline by default; --fetch allows preparation to download missing
verified inputs. Smoke/full run 11/41 benchmark JVMs (prep, verify, negative
controls and measurements), each with a 75 s timeout. Their wait allowances
sum to at most 825/3075 s, not a deadline for the command: preparation,
process launch and cleanup, and Python work are separate. A timeout aborts
without publishing PASS.
"""
import argparse
from contextlib import contextmanager
import csv
import ctypes
from ctypes import wintypes
from datetime import datetime
import json
import os
from pathlib import Path
import platform
import re
import statistics
import subprocess
import sys
import tempfile
import time
import zipfile

STRATEGIES = ("linked", "prelink")
MODES = ("parse", "miss", "hit")
JVM_TIMEOUT_SECONDS = 75
OPTS = ["-Xms64m", "-Xmx1g", "-Xss8m", "-XX:+UseG1GC", "-Dfile.encoding=UTF-8",
        "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"]
MAIN = "com.github._1c_syntax.bsl.context.platform.PairBench"
HBK_SHA = {
    "shcntx_ru.hbk": "f8e853952e63c447e17e53c39a57f9690769a67198a888185bd7f0230f96e14b",
    "shcntx_root.hbk": "800e7044715d2bf822b08e17e89c2571606fdb81f87216f06197a25de0a84b34",
    "shlang_ru.hbk": "077c9b0a479394d7df39165e5f06e9223fa9fa9a69c0269c2bd00d93fdb1cb5e",
    "shlang_root.hbk": "371a327532fed037e2107582bca466361d864ac7f0c01405a3127d14674f85a7",
    "shquery_ru.hbk": "dab4df702bc093607c44de2e1046ee116af31ea15e67192a5eefb409f62ed5f2",
    "shquery_root.hbk": "0d5b0a0bd990410cac911d24ede4512856ccc266e50153578f6b1cd18ab9036d",
}


class Counters(ctypes.Structure):
    _fields_ = [("cb", wintypes.DWORD), ("PageFaultCount", wintypes.DWORD)] + [
        (name, ctypes.c_size_t) for name in (
            "PeakWorkingSetSize", "WorkingSetSize", "QuotaPeakPagedPoolUsage", "QuotaPagedPoolUsage",
            "QuotaPeakNonPagedPoolUsage", "QuotaNonPagedPoolUsage", "PagefileUsage", "PeakPagefileUsage")]


mem = ctypes.WinDLL("psapi", use_last_error=True).GetProcessMemoryInfo
mem.argtypes = (wintypes.HANDLE, ctypes.POINTER(Counters), wintypes.DWORD)
mem.restype = wintypes.BOOL


def sha(path: Path) -> str:
    import hashlib
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def need(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def json_out(path: Path, obj) -> None:
    path.write_text(json.dumps(obj, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def csv_out(path: Path, rows) -> None:
    fields = list(dict.fromkeys(k for row in rows for k in row))
    with path.open("w", newline="", encoding="utf-8") as file:
        writer = csv.DictWriter(file, fields)
        writer.writeheader()
        writer.writerows(rows)


def hbk_digests(root: Path) -> dict:
    """Read only the six named HBK files; never enumerate or touch other files."""
    observed = {}
    for name, expected in HBK_SHA.items():
        path = root / name
        need(path.is_file() and not path.is_symlink(), f"Missing HBK input: {name}")
        actual = sha(path)
        need(actual == expected, f"HBK SHA-256 mismatch: {name}")
        observed[name] = actual
    return observed


def overlaps(left: Path, right: Path) -> bool:
    return left == right or left.is_relative_to(right) or right.is_relative_to(left)


def check_layout(project: Path, hbk_root: Path, out: Path, cache: Path) -> None:
    """Reject any physical overlap between HBK paths, out and cache before writes."""
    protected = [hbk_root.resolve(), *((hbk_root / name).resolve() for name in HBK_SHA)]
    for label, target in (("Output", out), ("Cache", cache)):
        for path in protected:
            need(not overlaps(target, path),
                 f"{label} directory must not overlap the HBK inputs")
        need(not target.is_relative_to(project),
             f"Use an external {label.lower()} directory")
    need(not overlaps(out, cache), "Use separate cache and output directories")


def user_base() -> Path:
    local = os.environ.get("LOCALAPPDATA")
    base = Path(local) if local else Path.home() / "AppData" / "Local"
    need(base.is_absolute(), "Set LOCALAPPDATA or use absolute --cache and --out paths")
    return base / "bsl-context-cache-bench"


def default_cache() -> Path:
    return user_base() / "cache"


def default_out() -> Path:
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    return user_base() / "runs" / f"{stamp}-{os.getpid()}"


@contextmanager
def run_environment(tmp: Path):
    keys = ("TEMP", "TMP", "TMPDIR")
    saved = {k: os.environ.get(k) for k in keys}
    old_tempdir = tempfile.tempdir
    old_bytecode = sys.dont_write_bytecode
    try:
        os.environ.update(dict.fromkeys(keys, str(tmp)))
        tempfile.tempdir = str(tmp)
        # Import the local build helpers without writing to the source checkout.
        sys.dont_write_bytecode = True
        yield
    finally:
        sys.dont_write_bytecode = old_bytecode
        tempfile.tempdir = old_tempdir
        for key, value in saved.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value


def child_runner(run: Path):
    def child(label, exe, args, expected_rc=0):
        stamp = run / "jvm" / label
        stamp.mkdir()
        home, tmp = stamp / "home", stamp / "tmp"
        home.mkdir()
        tmp.mkdir()
        env = {k: os.environ[k] for k in ("SystemRoot", "windir", "ComSpec", "PATHEXT", "Path", "OS",
               "PROCESSOR_ARCHITECTURE", "NUMBER_OF_PROCESSORS") if k in os.environ}
        env.update({k: str(tmp) for k in ("TEMP", "TMP", "TMPDIR")})
        env.update({k: str(home) for k in ("HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA")})
        command = list(map(str, [exe, f"-Djava.io.tmpdir={tmp}", f"-Duser.home={home}", *args]))
        stdout, stderr = stamp / "stdout.log", stamp / "stderr.log"
        start = time.monotonic()
        stop = start + JVM_TIMEOUT_SECONDS
        peak, calls, timeout = 0, 0, False
        with stdout.open("xb") as out, stderr.open("xb") as err:
            with subprocess.Popen(command, cwd=run, env=env, stdout=out, stderr=err) as proc:
                counters = Counters()
                counters.cb = ctypes.sizeof(counters)
                while True:
                    if mem(int(proc._handle), ctypes.byref(counters), counters.cb):
                        peak = max(peak, counters.PeakWorkingSetSize)
                        calls += 1
                    if proc.poll() is not None:
                        break
                    left = stop - time.monotonic()
                    if left <= 0:
                        proc.kill()
                        proc.wait()
                        timeout = True
                        break
                    time.sleep(min(left, 0.02))
                rc, pid = proc.returncode, proc.pid
        wall = (time.monotonic() - start) * 1000
        json_out(stamp / "process.json", dict(command=command, cwd=str(run), pid=pid, rc=rc, wallMs=wall,
                                             peakWorkingSetBytes=peak, peakQueries=calls, timeout=timeout))
        need(not timeout and rc == expected_rc, f"{label} exited {rc} (timeout={timeout}); see {stamp}")
        return dict(stdout=stdout, stderr=stderr, wallMs=wall, peakWorkingSetBytes=peak, pid=pid)
    return child


def exact_line(lines, key):
    matched = [s for s in lines if s.startswith(key + ",")]
    need(len(matched) == 1, f"Missing/duplicate output: {key}")
    return matched[0].removeprefix(key + ",")


def summarize(run: Path, rows, pairs: int) -> None:
    metrics = list(dict.fromkeys(k for row in rows for k in row
                   if k.endswith("Ms") or k.endswith("Bytes")))
    summary, paired, deltas = [], [], []

    def stats(x):
        return dict(n=len(x), median=statistics.median(x), min=min(x), max=max(x))

    for mode in MODES:
        for field in metrics:
            subset = [r for r in rows if r["mode"] == mode and field in r]
            for strategy in STRATEGIES:
                vals = [r[field] for r in subset if r["strategy"] == strategy]
                if vals:
                    summary.append(dict(mode=mode, strategy=strategy, metric=field, **stats(vals)))
            diff = []
            for pair in range(1, pairs + 1):
                group = {r["strategy"]: r for r in subset if r["pair"] == pair}
                if len(group) != 2:
                    continue
                a, b = [group[s][field] for s in STRATEGIES]
                d = b - a
                diff.append(d)
                deltas.append(dict(mode=mode, pair=pair, first=group["linked"]["first"], metric=field, linked=a,
                                   prelink=b, prelinkMinusLinked=d, prelinkMinusLinkedPct=100*d/a if a else None))
            if diff:
                paired.append(dict(mode=mode, metric=field, **stats(diff), prelinkLower=sum(x < 0 for x in diff),
                                   prelinkHigher=sum(x > 0 for x in diff)))
    csv_out(run / "summary.csv", summary)
    csv_out(run / "paired-summary.csv", paired)
    csv_out(run / "pairs.csv", deltas)


def run(args) -> int:
    need(args.hbk.is_dir(), "HBK directory is missing")
    hbk_root = args.hbk.resolve()
    project = Path(__file__).resolve().parent
    cache = (args.cache if args.cache is not None else default_cache()).resolve()
    out = (args.out if args.out is not None else default_out()).resolve()
    check_layout(project, hbk_root, out, cache)
    need(not out.exists(), f"Output directory must not exist: {out}")
    hbk = hbk_digests(hbk_root)
    out.mkdir(parents=True)
    for part in ("jvm", "images", "prep", "tmp"):
        (out / part).mkdir()
    with run_environment(out / "tmp"):
        return benchmark(args, hbk_root, hbk, cache, out)


def benchmark(args, hbk_root: Path, hbk: dict, cache: Path, out: Path) -> int:
    from model_v1b import build_model, runtime_classpath

    started = datetime.now().astimezone().isoformat()
    run_start = time.monotonic()

    build_dir = out / "build"
    model = build_model(cache, build_dir, fetch=args.fetch)
    cp = runtime_classpath(model)
    classes = model.classes_dir
    built = json.loads((build_dir / "build.json").read_text(encoding="utf-8"))
    evidence = dict(started=started, mode=args.mode, hostOs=platform.platform(),
                    cpu=os.environ.get("PROCESSOR_IDENTIFIER"), logicalCPUs=os.cpu_count(), javaOptions=OPTS,
                    hbk=hbk, model={k: built[k] for k in ("javac", "java", "sources", "classes", "transform")},
                    classSha={f.relative_to(classes).as_posix(): sha(f)
                              for f in sorted(classes.rglob("*.class"))})
    json_out(out / "inputs.json", evidence)
    child = child_runner(out)
    shas = []

    def check_hbk(label, phase):
        clock = time.monotonic_ns()
        observed = hbk_digests(hbk_root)
        need(observed == hbk, f"HBK mismatch at {label}/{phase}")
        shas.append(dict(sample=label, when=phase, ms=(time.monotonic_ns() - clock) / 1e6, **observed))
        csv_out(out / "hbk-sha.csv", shas)

    def invoke(label, mode, strategy, image=None, digest=None, second=None, expected_rc=0):
        no_hbk = mode in ("hit", "verify")
        check_hbk(label, "before")
        res = child(label, model.java, [*OPTS, f"-Dbench.noHbk={str(no_hbk).lower()}", "-cp", cp, MAIN, mode,
                    strategy, "-" if no_hbk else str(hbk_root), image or "-", digest or "-", second or "-",
                    classes], expected_rc=expected_rc)
        check_hbk(label, "after")
        lines = res["stdout"].read_text(encoding="utf-8").splitlines()
        if expected_rc:
            need("Wrong writer SHA" in res["stderr"].read_text(encoding="utf-8")
                 and not any(s.startswith(("HEAP,", "PROVIDER,", "EXACT,", "SEMANTIC,")) for s in lines),
                 "Wrong-SHA negative control did not fail at the trust boundary")
        else:
            need(exact_line(lines, "PID") == str(res["pid"]), f"Unexpected JVM PID: {label}")
            need(exact_line(lines, "HBK_ENTRIES") == ("0" if no_hbk else "4"), f"Unexpected parser calls: {label}")
            need(sum(s.startswith("CLASS_SOURCE,") for s in lines) == 10, f"Missing class gates: {label}")
        return res, lines

    paths = {s: out / "prep" / (s + ".bin") for s in STRATEGIES}
    _, prep = invoke("prep", "prep", "both", paths["linked"], second=paths["prelink"])
    digests = {s: sha(f) for s, f in paths.items()}
    snapshots = [dict(kind="prep", strategy=s, bytes=f.stat().st_size, sha256=digests[s]) for s, f in paths.items()]
    json_out(out / "snapshots.json", snapshots)
    for s, fingerprint in zip(STRATEGIES, ("EXACT", "SEMANTIC"), strict=True):
        _, restored = invoke("verify-" + s, "verify", s, paths[s], digests[s])
        for label in (fingerprint, "PROVIDER", "QUERY", "PROPERTIES"):
            need(exact_line(prep, label) == exact_line(restored, label), f"{s} SAME-PARSE audit mismatch: {label}")
        if s == "prelink":
            need(exact_line(restored, "RAW_REENCODE") == "OK", "Raw round-trip did not re-encode")
        invoke("reject-" + s, "verify", s, paths[s], "0" * 64, expected_rc=1)
    baseline = exact_line(prep, "PROVIDER")
    need(baseline.endswith(",true"), "Provider has no global context")
    query_line = exact_line(prep, "QUERY")
    need(" slots=698 " in f" {query_line} ", "Unexpected query slot count (expected 698)")
    need(" null=0 lookupMismatch=0 tableIndexFailures=0" in f" {query_line} ",
         "Unexpected unbound query slots")
    rows = []
    count = 6 if args.mode == "full" else 1
    for mode in MODES:
        for pair in range(1, count + 1):
            order = STRATEGIES if pair % 2 else STRATEGIES[::-1]
            for s in order:
                label = f"{len(rows)+1:03}-{mode}-{s}"
                image = paths[s] if mode == "hit" else out / "images" / (label + ".bin") if mode == "miss" else None
                if mode == "hit":
                    need(sha(image) == digests[s], f"Prep changed: {image}")
                res, log = invoke(label, mode, s, image, digests[s] if mode == "hit" else None)
                need(exact_line(log, "PROVIDER") == exact_line(log, "PROVIDER_AFTER_GC") == baseline,
                     f"Provider root shape differs: {label}")
                phases = dict((line.split(",")[1] + "Ms", float(line.split(",")[2]))
                              for line in log if line.startswith("METRIC,"))
                expected = {"totalMs"} | ({"readMs", "decodeMs", "imageShaExcludedMs"} if mode == "hit" else {"parseMs"})
                if mode != "hit" or s == "prelink":
                    expected.add("bindMs")
                if mode == "miss":
                    expected.update(("encodeMs", "writeMs"))
                need(set(phases) == expected, f"Wrong timing phases: {label}")
                need(abs(phases["totalMs"] - sum(v for k, v in phases.items() if k not in ("totalMs", "imageShaExcludedMs"))) < 0.00001,
                     f"Total does not match phases: {label}")
                used, committed, maximum = map(int, exact_line(log, "HEAP").split(","))
                need(0 < used <= committed <= maximum == 1024**3 and res["peakWorkingSetBytes"] > 0,
                     f"Invalid memory evidence: {label}")
                extra = {}
                if image is not None:
                    digest = sha(image)
                    need(mode != "hit" or digest == digests[s], "Hit image was modified")
                    extra = dict(imageBytes=image.stat().st_size, imageSha256=digest)
                    if mode == "miss":
                        snapshots.append(dict(kind=label, strategy=s, bytes=extra["imageBytes"], sha256=digest))
                        json_out(out / "snapshots.json", snapshots)
                rows.append(dict(sample=label, mode=mode, strategy=s, pair=pair, first=order[0], pid=res["pid"],
                                 **phases, javaProcessWallMs=res["wallMs"], peakWorkingSetBytes=res["peakWorkingSetBytes"],
                                 heapUsedBytes=used, heapCommittedBytes=committed,
                                 hbkParserEntries=int(exact_line(log, "HBK_ENTRIES")), **extra))
                csv_out(out / "samples.csv", rows)
                print(f"{label} {phases['totalMs']:.3f} ms", flush=True)
    need(hbk_digests(hbk_root) == hbk, "HBK inputs changed during run")
    summarize(out, rows, count)
    json_out(out / "result.json", dict(rc=0, measured=len(rows), pairsPerMode=count, provider=baseline,
             sameParseAudit="PASS", wrongShaRejection="PASS", elapsedSeconds=time.monotonic() - run_start,
             finished=datetime.now().astimezone().isoformat()))
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("smoke", "full"))
    parser.add_argument("--hbk", required=True, type=Path,
                        help="directory with the six pinned 8.3.27.2342 HBK files")
    parser.add_argument("--cache", type=Path,
                        help="external verified input cache (default: user cache); never overlaps HBK or --out")
    parser.add_argument("--out", type=Path,
                        help="fresh external run directory (default: under user runs directory); "
                             "never overlaps HBK or --cache")
    parser.add_argument("--fetch", action="store_true",
                        help="allow the preparation step to download missing pinned inputs; default is strictly offline "
                             "(no network attempt)")
    args = parser.parse_args(argv)
    try:
        return run(args)
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        print(f"bench: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
