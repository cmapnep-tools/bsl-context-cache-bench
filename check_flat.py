"""Offline integrity check of a real linked flat graph, with a same-class edge mutation."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import urlsplit
from urllib.request import url2pathname

sys.dont_write_bytecode = True
from bench import hbk_digests
import model_flat
import prepare


PACKAGE = model_flat.CHECK_PACKAGE
MODEL_PACKAGE = PACKAGE.removesuffix(".platform")
SOURCES = ("FlatGraphAudit", "FlatModelFacts", "FlatRealWrite", "FlatRealVerify")
READER_CLASSES = ("FlatRealVerify", "FlatSnapshotCodec", "FlatWire",
                  "FlatSchema", "FlatGraphAudit", "FlatModelFacts", "ModelShells")
OPTIONS = ["-Xmx2g", "-Xss8m", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
           "-Dstderr.encoding=UTF-8", "--add-opens", "java.base/java.util=ALL-UNNAMED"]
FORBIDDEN_LOAD = re.compile(
    r"(?:\.Platform(?:ContextGrabber|Finder)(?:[$ ]|$)|\.BilingualMerger(?:[$ ]|$)|"
    r"\.platform\.hbk\.|\.FlatSnapshotCodec\$Encoder(?:[$ ]|$)|\.FlatRealWrite(?:[$ ]|$))")
FORBIDDEN_INVOKE = re.compile(
    r"(?:PlatformContextGrabber|BilingualMerger|/platform/hbk/|processRawTypes|"
    r"bindBilingualValueType|resolveTypes|"
    r'(?:PlatformContextProvider|PlatformQueryContextProvider|PlatformContextStorage)\."<init>")')


def need(condition, reason):
    if not condition:
        raise ValueError(reason)


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def run(command, cwd, log, expected=0, timeout=180):
    with log.open("xb") as stream:
        child = subprocess.run(command, cwd=cwd, env=prepare.java_environment(),
                               stdout=stream, stderr=subprocess.STDOUT, timeout=timeout)
    need(child.returncode == expected, f"{log.name}: expected exit {expected}, got {child.returncode}; see {log}")
    return log.read_text(encoding="utf-8", errors="replace")


def reader_classpath(classes, checks, out):
    """Project the original classes byte-for-byte, omitting all HBK entry points/dependencies."""
    manifest = {}
    for label, src in (("reader-model", classes), ("reader-checks", checks)):
        dest = out / label
        manifest[label] = {}
        for path in sorted(src.rglob("*.class")):
            relative = path.relative_to(src)
            name = ".".join(relative.with_suffix("").parts)
            if FORBIDDEN_LOAD.search(name):
                continue
            if label == "reader-model":
                if not name.startswith((MODEL_PACKAGE + ".api.", PACKAGE + ".")):
                    continue
            elif relative.stem.split("$", 1)[0] not in READER_CLASSES:
                continue
            target = dest / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            data = path.read_bytes()
            target.write_bytes(data)
            digest = hashlib.sha256(data).hexdigest()
            need(sha(target) == digest, f"Reader class copy differs: {name}")
            manifest[label][name] = digest
        need(manifest[label], f"Empty projection: {label}")
    (out / "reader-classes.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return out / "reader-model", out / "reader-checks", manifest


def verify_boundary(javap, cp, readers, out):
    text = run([javap, "-classpath", cp, "-c", "-p", *readers],
               out, out / "verify-bytecode.txt")
    for line in text.splitlines():
        if "//" in line:
            need(not FORBIDDEN_INVOKE.search(line), f"Reader references parse/bind/constructor: {line.strip()}")


def verify_loads(log, origins):
    need("FlatSnapshotCodec$Decoder " in log and not FORBIDDEN_LOAD.search(log),
         "Missing decoder or loaded writer/parser/merge class")
    for name, uri in re.findall(r"\[class,load\] (\S+) source: (file:\S+)", log):
        actual = Path(url2pathname(urlsplit(uri).path)).resolve()
        if name.startswith(MODEL_PACKAGE + "."):
            need(actual == origins.get(name), f"Unexpected loaded class origin: {name}")
        else:
            need(actual == origins["spring"], f"Unexpected third-party class: {name}")


def counter(text, pattern):
    match = re.search(pattern, text, re.M)
    if match is None:
        raise ValueError(f"Missing counter: {pattern}")
    return int(match.group(1))


def check(cache, hbk, out):
    need(not out.exists(), "Use a new output directory")
    need(not any(out.is_relative_to(path) or path.is_relative_to(out)
                 for path in (hbk, cache, prepare.ROOT)), "Use a separate external output directory")
    need(not any(hbk.is_relative_to(path) or path.is_relative_to(hbk)
                 for path in (cache, prepare.ROOT)), "Use a separate read-only HBK directory")
    before = hbk_digests(hbk)
    out.mkdir(parents=True, exist_ok=False)
    try:
        build = out / "build"
        run([sys.executable, "-B", prepare.ROOT / "model_flat.py", "--codec-check", "--cache", cache,
             "--out", build], out, out / "build.log", timeout=240)
        metadata = json.loads((build / "build.json").read_text(encoding="utf-8"))
        checks, classes, spring, *_ = map(Path, metadata["runtime_classpath"])
        cp = os.pathsep.join(metadata["runtime_classpath"])
        javac, _ = prepare.jdk_program("JDK21_HOME", "javac", r"^javac 21(?:[.\s+]|$)")
        java, _ = prepare.jdk_program("JDK25_HOME", "java", r'^.*version "25\.0\.2"')
        run([javac, "-encoding", "UTF-8", "--release", "21", "-proc:none", "-cp", cp, "-d", checks,
             *(prepare.ROOT / "flat" / (name + ".java") for name in SOURCES)], out, out / "javac.log")
        reader_model, reader_checks, manifest = reader_classpath(classes, checks, out)
        reader_cp = os.pathsep.join(map(str, (reader_checks, reader_model, spring)))
        verify_boundary(javac.with_name("javap" + javac.suffix), reader_cp, manifest["reader-checks"], out)
        origins = {name: out / folder for folder, entries in manifest.items() for name in entries}
        origins["spring"] = spring

        writer = out / "writer"
        writer.mkdir()
        written = run([java, *OPTIONS, "-cp", cp, PACKAGE + ".FlatRealWrite", hbk, writer],
                      writer, writer / "run.log")
        need("MUTATION " in written, "Missing mutation proof")
        snapshots = {name: sha(writer / name) for name in ("real.flat", "changed-self.flat")}
        need(len(set(snapshots.values())) == 2, "Mutation did not change image SHA")
        before_bytes = (writer / "real.flat").read_bytes()
        after_bytes = (writer / "changed-self.flat").read_bytes()
        differing = [i for i, (a, b) in enumerate(zip(before_bytes, after_bytes)) if a != b]
        need(len(before_bytes) == len(after_bytes) and differing and differing[-1] - differing[0] < 4,
             "Mutation changed more than one 32-bit-slot span")

        pids = [counter(written, r"^PID=(\d+)$")]
        direct_self = counter(written, r"^IDENTITY propertySelf=(\d+) ")
        exits = {}
        for label, name, rc in (("verify", "real.flat", 0), ("negative", "changed-self.flat", 3)):
            cwd = out / label
            cwd.mkdir()
            result = run([java, *OPTIONS, "-Xlog:class+load=info:file=classes.log", "-cp", reader_cp,
                          PACKAGE + ".FlatRealVerify", writer / name, snapshots[name], writer / "expected.txt",
                          reader_model, reader_checks, spring], cwd, cwd / "run.log", expected=rc)
            exits[label] = rc  # run() returned only after checking the actual exit code.
            pids.append(counter(result, r"^PID=(\d+)$"))
            log = (cwd / "classes.log").read_text(encoding="utf-8")
            verify_loads(log, origins)
            need(f"DECODE=OK SHA={snapshots[name]}" in result, f"{label}: image was not decoded")
            if rc == 0:
                need("EXACT_MATCH=true SUMMARY_MATCH=true" in result and "FACT_FAILURES=0" in result,
                     "Positive graph checks did not pass")
            else:
                need("EXACT_MATCH=false" in result and re.search(r"^FACT_FAILURES=[1-9]\d*$", result, re.M),
                     "Changed target was not rejected by both EXACT and identity checks")
                need(counter(result, r"^IDENTITY propertySelf=(\d+) ") == direct_self - 1,
                     "Changed target did not remove exactly one self edge")
        need(len(set(pids)) == 3, "Expected three separate JVMs")
    finally:
        after = hbk_digests(hbk)
        (out / "hbk-sha.json").write_text(json.dumps({"before": before, "after": after}, indent=2) + "\n",
                                         encoding="utf-8")
        need(before == after, "HBK inputs changed")
    (out / "result.json").write_text(json.dumps({"snapshots": snapshots, "pids": pids, "exits": exits,
                                                "changed_byte_offsets": differing, "status": "PASS"},
                                               indent=2) + "\n", encoding="utf-8")
    print("Flat integrity PASS: original EXACT/identity match; same-class mutation decoded and rejected.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("cache", "hbk", "out"):
        parser.add_argument("--" + option, required=True, type=Path)
    args = parser.parse_args()
    try:
        check(args.cache.resolve(), args.hbk.resolve(), args.out.resolve())
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"check_flat: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
