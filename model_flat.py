"""Compile the unmodified pinned model offline and check reconstruction identity."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import zipfile

sys.dont_write_bytecode = True
import prepare


ROOT = prepare.ROOT
CHECK_PACKAGE = "com.github._1c_syntax.bsl.context.platform"
CHECK_SOURCES = ("ModelShells.java", "ModelIdentityCheck.java")
CODEC_SOURCES = ("FlatSchema.java", "FlatWire.java", "FlatSnapshotCodec.java", "FlatCodecCheck.java")


def stage_original(cache: Path, out: Path) -> tuple[prepare.Model, dict[str, str]]:
    cache, out = cache.resolve(), out.resolve()
    if (cache.is_relative_to(ROOT) or out.is_relative_to(ROOT)
            or cache.is_relative_to(out) or out.is_relative_to(cache)):
        raise ValueError("Use separate cache and output directories outside the project")
    if not cache.is_dir() or out.exists():
        raise ValueError("The offline cache must exist and the output must not exist")

    locked = json.loads((ROOT / "inputs.lock.json").read_text(encoding="utf-8"))
    commit = locked["source"]["commit"]
    if not re.fullmatch(r"[a-f0-9]{40}", commit):
        raise ValueError("Expected a full pinned source commit")
    archive = prepare.input_bytes(cache, f"bsl-context-{commit}.zip", "",
                                  locked["source"]["sha256"], fetch=False)
    files = prepare.source_files(archive, commit)
    jars = {}
    roles = {"runtime": [], "asm": [], "processor": []}
    for spec in locked["jars"]:
        parts = spec["gav"].split(":")
        if len(parts) != 3 or not all(
                re.fullmatch(r"[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*", part) for part in parts):
            raise ValueError(f"Invalid Maven coordinate: {spec['gav']}")
        _, artifact, version = parts
        name = f"{artifact}-{version}.jar"
        if name in jars:
            raise ValueError(f"Duplicate JAR: {name}")
        jars[name] = prepare.input_bytes(cache, name, "", spec["sha256"], fetch=False)
        roles[spec["role"]].append(out / "lib" / name)
    (spring,) = roles["asm"]
    (lombok,) = roles["processor"]
    javac, javac_version = prepare.jdk_program("JDK21_HOME", "javac", r"^javac 21(?:[.\s+]|$)")
    java, java_version = prepare.jdk_program("JDK25_HOME", "java", r'^.*version "25\.0\.2"')

    out.mkdir(parents=True, exist_ok=False)
    src = out / "src"
    (out / "LICENSE.md").write_bytes(files.pop("LICENSE.md"))
    hashes = {}
    for name, data in sorted(files.items()):
        rel = name.removeprefix(prepare.SOURCE_PREFIX)
        path = src / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        hashes[rel] = hashlib.sha256(data).hexdigest()
    (src / "lombok.config").write_bytes(b"config.stopBubbling = true\n")
    (out / "lib").mkdir()
    for name, data in jars.items():
        (out / "lib" / name).write_bytes(data)

    return (prepare.Model(out, src, out / "classes", javac, java, javac_version,
                          java_version, tuple(roles["runtime"]), spring, lombok), hashes)


def verify_sources(model: prepare.Model, hashes: dict[str, str]) -> None:
    actual = {p.relative_to(model.source_dir).as_posix()
              for p in model.source_dir.rglob("*.java")}
    if actual != hashes.keys():
        raise ValueError("Staged Java source set differs from the verified archive")
    for name, digest in hashes.items():
        prepare.verify((model.source_dir / name).read_bytes(), digest, name)


def check_identity(model: prepare.Model, codec_check: bool) -> str:
    check_classes = model.work_dir / "check-classes"
    check_classes.mkdir()
    model_cp = os.pathsep.join(map(str, (model.classes_dir, model.asm_jar, *model.runtime_jars)))
    runtime_cp = os.pathsep.join((str(check_classes), model_cp))
    run_options = dict(cwd=model.work_dir, env=prepare.java_environment(), check=True, timeout=120)
    sources = CHECK_SOURCES + CODEC_SOURCES if codec_check else CHECK_SOURCES
    subprocess.run(
        [model.javac, "-encoding", "UTF-8", "--release", "21", "-proc:none",
         "-cp", model_cp, "-d", check_classes, *(ROOT / "flat" / name for name in sources)],
        **run_options,
    )
    subprocess.run(
        [model.java, "-cp", runtime_cp, CHECK_PACKAGE + ".ModelIdentityCheck",
         model.classes_dir, check_classes, model.asm_jar, runtime_cp],
        **run_options,
    )
    if codec_check:
        check_codec(model, runtime_cp)
    return runtime_cp


def check_codec(model: prepare.Model, classpath: str) -> None:
    command = [model.java, "-cp", classpath, CHECK_PACKAGE + ".FlatCodecCheck"]
    options = dict(cwd=model.work_dir, env=prepare.java_environment(), check=True, timeout=120)
    snapshot = model.work_dir / "fixture.flat"
    subprocess.run([*command, "write", snapshot], **options)
    subprocess.run([*command, "read", snapshot], **options)

    data = snapshot.read_bytes()
    # Header: magic, version, schema, two roots, string count, node count.
    # After the length-delimited pool the platform root starts with a one-byte tag.
    (string_count,) = struct.unpack_from(">I", data, 20)
    offset = 28
    for _ in range(string_count):
        (length,) = struct.unpack_from(">I", data, offset)
        offset += 4 + length
    bad_id = bytearray(data)
    struct.pack_into(">I", bad_id, offset + 1, 0x7fffffff)
    for name, corrupted, reason in (
        ("bad-version", data[:4] + struct.pack(">I", 0x7fffffff) + data[8:], "Unsupported snapshot version"),
        ("bad-schema", data[:8] + struct.pack(">I", 0x7fffffff) + data[12:], "Unsupported snapshot schema"),
        ("bad-length", data[:20] + struct.pack(">I", 0x7fffffff) + data[24:], "Invalid string count"),
        ("truncated", data[:-1], "Truncated snapshot"),
        ("bad-id", bad_id, "Bad object ID in node"),
        ("extra-bytes", data + b"\x00", "Extra snapshot bytes"),
    ):
        path = model.work_dir / (name + ".flat")
        with path.open("xb") as stream:
            stream.write(corrupted)
        subprocess.run([*command, "reject", path, reason], **options)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", required=True, type=Path, help="external locked input cache")
    parser.add_argument("--out", required=True, type=Path, help="new external output directory")
    parser.add_argument("--codec-check", action="store_true", help="run the codec fixture in separate JVMs")
    args = parser.parse_args()
    try:
        model, hashes = stage_original(args.cache, args.out)
        verify_sources(model, hashes)
        prepare.compile_model(model)
        verify_sources(model, hashes)
        classpath = check_identity(model, args.codec_check)
        metadata = {
            "javac": model.javac_version,
            "java": model.java_version,
            "sources": len(hashes),
            "classes": sum(1 for _ in model.classes_dir.rglob("*.class")),
            "source_sha256": hashes,
            "runtime_classpath": classpath.split(os.pathsep),
        }
        (model.work_dir / "build.json").write_text(json.dumps(metadata, indent=2) + "\n",
                                                  encoding="utf-8")
        print(f"Verified {metadata['sources']} Java source SHA-256 digests; "
              f"compiled {metadata['classes']} model classes.")
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        print(f"model_flat: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
