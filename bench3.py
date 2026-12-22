"""Offline Windows benchmark: linked and prelink V1b @Value vs flat original record.

Run smoke (9 samples) first; full (54 samples) uses each of the six permutations
once per mode. Builds, snapshot audits and negative controls are not samples.
HBK and image SHA I/O is outside totalMs; these are not cold filesystem runs.
Flat uses the path codec end to end (combined read/decode and encode/write).
"""

import argparse
import csv
from hashlib import sha256
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
import time
import zipfile

sys.dont_write_bytecode = True
import bench
import check_flat
import model_v1b
import summarize3 as protocol


ROOT = Path(__file__).resolve().parent
PACKAGE = check_flat.PACKAGE
OPTIONS = [*bench.OPTS, "--add-opens", "java.base/java.util=ALL-UNNAMED"]
need = bench.need


def manifest(directory, suffix):
    return {f.relative_to(directory).as_posix(): bench.sha(f)
            for f in sorted(directory.rglob("*" + suffix))}


def build(cache, hbk, out):
    original = out / "flat-prep"
    check_flat.check(cache, hbk, original)
    verdict = json.loads((original / "result.json").read_text(encoding="utf-8"))
    need(verdict["status"] == "PASS" and verdict["exits"] == {"verify": 0, "negative": 3},
         "Flat same-parse audit did not pass")
    original_build = original / "build"
    meta = json.loads((original_build / "build.json").read_text(encoding="utf-8"))
    checks, classes, original_spring, *jars = map(Path, meta["runtime_classpath"])
    model = model_v1b.build_model(cache, out / "v1b-build", fetch=False)
    spring = model.asm_jar
    runtime = (spring, *model.runtime_jars)
    need([(j.name, bench.sha(j)) for j in (original_spring, *jars)]
         == [(j.name, bench.sha(j)) for j in runtime], "Build dependency digests differ")
    cp = os.pathsep.join(map(str, (checks, classes, *runtime)))
    check_flat.run([model.javac, "-encoding", "UTF-8", "--release", "21", "-proc:none",
                    "-cp", cp, "-d", checks, ROOT / "flat" / "FlatBench.java"],
                   out, out / "flat-bench-javac.log")
    reader_checks, reader_model = original / "reader-checks", original / "reader-model"
    rel = Path(*PACKAGE.split(".")) / "FlatBench.class"
    with (reader_checks / rel).open("xb") as target:
        target.write((checks / rel).read_bytes())

    def classpath(*dirs):
        return os.pathsep.join(map(str, (*dirs, *runtime)))

    evidence = dict(profileModels=protocol.BUILD, hostOs=platform.platform(),
                    cpu=os.environ.get("PROCESSOR_IDENTIFIER"), logicalCPUs=os.cpu_count(),
                    javaOptions=OPTIONS, javaVersion=model.java_version, javacVersion=model.javac_version,
                    javaSha256=bench.sha(model.java), javacSha256=bench.sha(model.javac),
                    commonRuntimeSha256={j.name: bench.sha(j) for j in runtime},
                    sources={"v1b-value": manifest(model.source_dir, ".java"),
                             "original-record": meta["source_sha256"],
                             "flat-harness": manifest(ROOT / "flat", ".java"),
                             "driver": {name: bench.sha(ROOT / name) for name in
                                        ("bench3.py", "summarize3.py", "check_flat.py", "bench.py",
                                         "prepare.py", "model_flat.py", "model_v1b.py", "inputs.lock.json")}},
                    classes={str(d.relative_to(out)): manifest(d, ".class") for d in
                             (model.classes_dir, classes, checks, reader_model, reader_checks)})
    flat = (cp, classes, checks)
    flat_hit = (classpath(reader_checks, reader_model), reader_model, reader_checks)
    return model, classpath(model.classes_dir), flat, flat_hit, verdict, evidence


def run(args, out, hbk, cache):
    started = time.monotonic()
    initial = bench.hbk_digests(hbk)
    model, v1b_cp, flat, flat_hit, flat_audit, evidence = build(cache, hbk, out)
    evidence.update(profile=args.profile, hbk=initial, flatAudit=flat_audit)
    bench.json_out(out / "inputs.json", evidence)
    child = bench.child_runner(out)
    pins = []
    pids = set(flat_audit["pids"])

    def pin_hbk(label, phase):
        start = time.monotonic_ns()
        observed = bench.hbk_digests(hbk)
        need(observed == initial, f"HBK mismatch: {label}/{phase}")
        digest = sha256(json.dumps(observed, sort_keys=True).encode("ascii")).hexdigest()
        pins.append(dict(sample=label, when=phase, setSha256=digest,
                         elapsedNs=time.monotonic_ns() - start, **observed))
        bench.csv_out(out / "hbk-sha.csv", pins)
        return digest

    def invoke(label, mode, strategy, image=None, digest=None, second=None, reject=None):
        no_hbk = mode in ("hit", "verify")
        flags = [*OPTIONS, f"-Dbench.noHbk={str(no_hbk).lower()}"]
        bin_arg = "-" if no_hbk else hbk
        if strategy == "flat":
            cp, classes, checks = flat_hit if no_hbk else flat
            command = [*flags, "-cp", cp, PACKAGE + ".FlatBench", mode,
                       bin_arg, image or "-", digest or "-", classes, checks, model.asm_jar]
        else:
            command = [*flags, "-cp", v1b_cp, bench.MAIN, mode, strategy,
                       bin_arg, image or "-", digest or "-", second or "-", model.classes_dir]
        before = pin_hbk(label, "before")
        try:
            result = child(label, model.java, command, expected_rc=1 if reject else 0)
        finally:
            after = pin_hbk(label, "after")
        need(before == after, f"HBK set changed: {label}")
        lines = result["stdout"].read_text(encoding="utf-8").splitlines()
        pid = result["pid"]
        need(bench.exact_line(lines, "PID") == str(pid) and pid not in pids, f"Invalid JVM PID: {label}")
        pids.add(pid)
        if reject:
            stderr = result["stderr"].read_text(encoding="utf-8")
            need(reject in stderr and not any(s.startswith(("HEAP,", "METRIC,", "PROVIDER,", "EXACT,",
                                                           "SEMANTIC,")) for s in lines),
                 f"Negative control did not stop at image pin: {label}")
        else:
            entries = "0" if no_hbk else "unmeasured" if strategy == "flat" else "4"
            need(bench.exact_line(lines, "HBK_ENTRIES") == entries, f"Invalid HBK evidence: {label}")
            need(sum(s.startswith("CLASS_SOURCE,") for s in lines) == (9 if strategy == "flat" else 10),
                 f"Missing class origin gates: {label}")
        return result, lines, before, after

    exact = bench.exact_line
    images = {s: out / "prep" / (s + ".bin") for s in protocol.STRATEGIES}
    images["flat"] = out / "flat-prep" / "writer" / "real.flat"
    _, prep, _, _ = invoke("prep-v1b", "prep", "both", images["linked"], second=images["prelink"])
    digests = {s: bench.sha(path) for s, path in images.items()}
    snapshots = {s: dict(sha256=digests[s], bytes=path.stat().st_size, path=str(path.relative_to(out)))
                 for s, path in images.items()}
    bench.json_out(out / "prep-snapshots.json", snapshots)
    need(digests["flat"] == flat_audit["snapshots"]["real.flat"], "Flat prep image was modified")
    baseline = exact(prep, "PROVIDER")
    query = exact(prep, "QUERY")
    need(baseline.endswith(",true") and " slots=698 " in f" {query} "
         and " null=0 lookupMismatch=0 tableIndexFailures=0" in f" {query} ",
         "Unexpected V1b prep facts")
    writer_log = (images["flat"].parent / "run.log").read_text(encoding="utf-8")
    shape = re.findall(r"^ROOTS contexts=(\d+) global=(true) tables=(\d+) elements=(\d+) ", writer_log, re.M)
    need(len(shape) == 1 and ",".join(shape[0][i] for i in (0, 2, 3, 1)) == baseline,
         "Original-record and V1b prep provider shapes differ")
    for strategy, fingerprint in (("linked", "EXACT"), ("prelink", "SEMANTIC")):
        image, digest = images[strategy], digests[strategy]
        _, restored, _, _ = invoke("verify-" + strategy, "verify", strategy, image, digest)
        for field in (fingerprint, "PROVIDER", "QUERY", "PROPERTIES"):
            need(exact(prep, field) == exact(restored, field), f"{strategy} same-parse mismatch: {field}")
        if strategy == "prelink":
            need(exact(restored, "RAW_REENCODE") == "OK", "Prelink did not re-encode")
        invoke("reject-" + strategy, "verify", strategy, image, "0" * 64, reject="Wrong writer SHA")
    invoke("reject-flat", "hit", "flat", images["flat"], "0" * 64, reject="Wrong writer SHA")
    bench.json_out(out / "prep-result.json", dict(linked="EXACT", prelink="SEMANTIC+RAW_REENCODE",
                   flat="EXACT+IDENTITY+EDGE_MUTATION", wrongWriterSha="PASS", provider=baseline))

    samples = out / "samples.csv"
    with samples.open("x", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=protocol.FIELDS)
        writer.writeheader()
        for i, (mode, block, position, strategy) in enumerate(protocol.schedule(args.profile), 1):
            label = f"{i:03}-{mode}-{strategy}"
            image, expected_sha = None, None
            if mode == "hit":
                image, expected_sha = images[strategy], digests[strategy]
                need(bench.sha(image) == expected_sha, f"Prep changed: {strategy}")
            elif mode == "miss":
                image = out / "images" / (label + ".bin")
            result, log, before, after = invoke(label, mode, strategy, image, expected_sha)
            need(exact(log, "PROVIDER") == exact(log, "PROVIDER_AFTER_GC") == baseline,
                 f"Provider root shape differs: {label}")
            timing = {}
            for line in log:
                if line.startswith("METRIC,"):
                    _, name, value = line.split(",")
                    key = name + "Ms"
                    need(key not in timing, f"Duplicate phase: {label}/{name}")
                    timing[key] = value
            expected_phases = {*protocol.timed_phases(mode, strategy), "totalMs"}
            if mode == "hit":
                expected_phases.add("imageShaExcludedMs")
            need(timing.keys() == expected_phases, f"Unexpected phases: {label}")
            used, committed, maximum = map(int, exact(log, "HEAP").split(","))
            row = dict(profile=args.profile, sample=label, mode=mode, block=block, position=position,
                       strategy=strategy, model=protocol.BUILD[strategy], pid=result["pid"],
                       provider=baseline, hbkBeforeSha256=before, hbkAfterSha256=after,
                       hbkParserEntries=exact(log, "HBK_ENTRIES"), **timing,
                       javaProcessWallMs=f"{result['wallMs']:.6f}", peakWorkingSetBytes=result["peakWorkingSetBytes"],
                       heapUsedBytes=used, heapCommittedBytes=committed, heapMaxBytes=maximum)
            if image is not None:
                digest = bench.sha(image)
                size = image.stat().st_size
                need(mode != "hit" or (digest, size) == (expected_sha, snapshots[strategy]["bytes"]),
                     f"Hit image changed: {label}")
                row.update(imageSha256=digest, imageBytes=size)
            writer.writerow(row)
            stream.flush()
            print(f"{label} {timing['totalMs']} ms", flush=True)

    need(bench.hbk_digests(hbk) == initial, "HBK inputs changed during run")
    measured = protocol.summarize_csv(samples, args.profile, out / "summary")
    bench.json_out(out / "result.json", dict(status="PASS", measured=measured, profile=args.profile,
                   blocksPerMode=protocol.COUNTS[args.profile], elapsedSeconds=time.monotonic() - started))
    print(f"PASS: {measured} measured JVMs.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", choices=protocol.COUNTS)
    for option in ("hbk", "cache", "out"):
        parser.add_argument("--" + option, type=Path, required=True)
    args = parser.parse_args()
    try:
        out, hbk, cache = (p.resolve() for p in (args.out, args.hbk, args.cache))
        bench.check_layout(ROOT, hbk, out, cache)
        need(hbk.is_dir() and cache.is_dir(), "HBK directory and offline cache are required")
        out.mkdir(parents=True, exist_ok=False)
        for part in ("jvm", "images", "prep", "tmp"):
            (out / part).mkdir()
        with bench.run_environment(out / "tmp"):
            run(args, out, hbk, cache)
    except (OSError, ValueError, KeyError, csv.Error, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        print(f"bench3: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
