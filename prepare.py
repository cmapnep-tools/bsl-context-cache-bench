"""Prepare the pinned public bsl-context model without a build system.

P2 can call stage_model(), augment its fresh source_dir, and call
compile_model() once. The compile output is not yet transformed for serialization.
"""

import argparse
from dataclasses import dataclass
import hashlib
import io
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import unicodedata
import urllib.request
import zipfile


ROOT = Path(__file__).resolve().parent
MAVEN = "https://repo.maven.apache.org/maven2"
UPSTREAM = "https://codeload.github.com/1c-syntax/bsl-context/zip"
SOURCE_PREFIX = "src/main/java/"
PATCH_TARGET = "com/github/_1c_syntax/bsl/context/platform/PlatformContextType.java"
MAX_INPUT = 16 * 1024 * 1024
MAX_UNPACKED = 32 * 1024 * 1024


@dataclass(frozen=True)
class Model:
    work_dir: Path
    source_dir: Path
    classes_dir: Path
    javac: Path
    java: Path
    javac_version: str
    java_version: str
    runtime_jars: tuple[Path, ...]
    asm_jar: Path
    lombok_jar: Path


def verify(data: bytes, expected: str, label: str) -> bytes:
    actual = hashlib.sha256(data).hexdigest()
    if actual != expected:
        raise ValueError(f"{label}: SHA-256 mismatch (expected {expected}, got {actual})")
    return data


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def input_bytes(cache: Path, name: str, url: str, digest: str, fetch: bool = True) -> bytes:
    path = cache / name
    if path.is_symlink() or (path.exists() and not path.is_file()):
        raise ValueError(f"Not a regular cache file: {path}")
    try:
        with path.open("rb") as stream:
            data = stream.read(MAX_INPUT + 1)
    except FileNotFoundError:
        if not fetch:
            raise ValueError(f"Missing cached input (offline mode): {name}") from None
        opener = urllib.request.build_opener(NoRedirect())
        request = urllib.request.Request(url, headers={"User-Agent": "bsl-context-cache-bench/1"})
        with opener.open(request, timeout=60) as stream:
            data = stream.read(MAX_INPUT + 1)
        if len(data) > MAX_INPUT:
            raise ValueError(f"Input too large: {url}")
        verify(data, digest, url)
        # Readers see either a complete verified object or no cache file.
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as tmp:
            pending = Path(tmp.name)
            try:
                tmp.write(data)
                tmp.close()
                os.replace(pending, path)
            finally:
                pending.unlink(missing_ok=True)
        return data
    if len(data) > MAX_INPUT:
        raise ValueError(f"Input too large: {path}")
    return verify(data, digest, str(path))


def portable_part(part: str) -> bool:
    return (
        bool(part)
        and not part.endswith((".", " "))
        and not re.search(r'[<>:"\\|?*\x00-\x1f\x7f]', part)
        and not re.fullmatch(r"CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]",
                             part.split(".", 1)[0].rstrip().upper())
    )


def source_files(data: bytes, commit: str) -> dict[str, bytes]:
    """Read only regular Java files and the license, never extract ZIP entries."""
    root = f"bsl-context-{commit}"
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        entries = archive.infolist()
        if archive.comment != commit.encode("ascii"):
            raise ValueError("Unexpected GitHub archive commit")
        if len(entries) > 4000 or sum(e.file_size for e in entries) > MAX_UNPACKED:
            raise ValueError("Archive exceeds expansion limits")
        seen = {}
        selected = {}
        for entry in entries:
            name = entry.orig_filename
            directory = name.endswith("/")
            parts = name.removesuffix("/").split("/")
            mode = stat.S_IFMT(entry.external_attr >> 16)
            if (parts[0] != root or not all(map(portable_part, parts))
                    or (len(parts) == 1 and not directory)
                    or mode not in (0, stat.S_IFDIR if directory else stat.S_IFREG)
                    or entry.external_attr & 0x400 or entry.flag_bits & 1):
                raise ValueError(f"Unsafe archive entry: {name!r}")
            # Check parents too: case/Unicode aliases and file-vs-directory collisions.
            for idx in range(1, len(parts) + 1):
                key = tuple(unicodedata.normalize("NFC", p).casefold() for p in parts[:idx])
                kind = directory or idx < len(parts)
                spelling = tuple(parts[:idx])
                previous = seen.setdefault(key, (spelling, kind, False))
                if previous[:2] != (spelling, kind) or (idx == len(parts) and previous[2]):
                    raise ValueError(f"Duplicate or colliding archive entry: {name!r}")
                if idx == len(parts):
                    seen[key] = (spelling, kind, True)
            rel = "/".join(parts[1:])
            if not directory and (rel == "LICENSE.md"
                                  or (rel.startswith(SOURCE_PREFIX) and rel.endswith(".java"))):
                selected[rel] = entry
        if "LICENSE.md" not in selected or SOURCE_PREFIX + PATCH_TARGET not in selected:
            raise ValueError("Archive is missing the upstream license or model source")
        return {name: archive.read(entry) for name, entry in selected.items()}


def apply_value(original: bytes, patch: bytes, locked: dict) -> bytes:
    """Apply just this one pinned unified diff, without fuzzy matching or path writes."""
    verify(original, locked["before_sha256"], "PlatformContextType before patch")
    before = original.splitlines(keepends=True)
    after = []
    cursor = 0
    lines = patch.splitlines(keepends=True)
    path = (SOURCE_PREFIX + PATCH_TARGET).encode("ascii")
    if lines[2:4] != [b"--- a/" + path + b"\n", b"+++ b/" + path + b"\n"]:
        raise ValueError("Unexpected patch target")
    i = 4
    while i < len(lines):
        header = re.match(rb"@@ -(\d+),(\d+) \+(\d+),(\d+) @@", lines[i])
        if header is None:
            raise ValueError("Unexpected patch hunk")
        old_at, old_count, new_at, new_count = map(int, header.groups())
        start = old_at - 1
        if not cursor <= start <= len(before):
            raise ValueError("Invalid patch offset")
        after.extend(before[cursor:start])
        if len(after) != new_at - 1:
            raise ValueError("Invalid patched offset")
        cursor = start
        added = 0
        i += 1
        while i < len(lines) and not lines[i].startswith(b"@@ "):
            op, content = lines[i][:1], lines[i][1:]
            if op in (b" ", b"-"):
                if cursor >= len(before) or before[cursor] != content:
                    raise ValueError("Patch context does not match")
                cursor += 1
            if op in (b" ", b"+"):
                after.append(content)
                added += 1
            if op not in (b" ", b"-", b"+"):
                raise ValueError("Unexpected patch line")
            i += 1
        if (cursor - start, added) != (old_count, new_count):
            raise ValueError("Invalid patch hunk length")
    return verify(b"".join(after + before[cursor:]), locked["after_sha256"],
                  "PlatformContextType after patch")


def java_environment() -> dict[str, str]:
    return {k: v for k, v in os.environ.items()
            if k.upper() not in {"CLASSPATH", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS",
                                 "JDK_JAVA_OPTIONS", "JDK_JAVAC_OPTIONS"}}


def jdk_program(variable: str, name: str, pattern: str) -> tuple[Path, str]:
    if not os.environ.get(variable):
        raise ValueError(f"Set {variable} to the required JDK home")
    exe = name + (".exe" if os.name == "nt" else "")
    command = Path(os.environ[variable]).resolve(strict=True) / "bin" / exe
    result = subprocess.run([command, "-version"], check=True, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True, errors="replace",
                            env=java_environment(), timeout=20)
    version = result.stdout.strip()
    if not re.search(pattern, version, re.MULTILINE):
        raise ValueError(f"Unexpected version from {variable}: {version}")
    return command, version


def stage_model(cache: Path, out: Path, fetch: bool = True) -> Model:
    """Verify all inputs, then stage mutable sources and private verified JAR copies."""
    cache, out = cache.resolve(), out.resolve()
    if (cache.is_relative_to(ROOT) or out.is_relative_to(ROOT)
            or cache.is_relative_to(out) or out.is_relative_to(cache)):
        raise ValueError("Use separate cache and output directories outside the project")
    if out.exists():
        raise ValueError(f"Output directory must not exist: {out}")

    locked = json.loads((ROOT / "inputs.lock.json").read_text(encoding="utf-8"))
    commit = locked["source"]["commit"]
    if not re.fullmatch(r"[a-f0-9]{40}", commit):
        raise ValueError("Expected a full pinned source commit")
    patch = verify((ROOT / "value.patch").read_bytes().replace(b"\r\n", b"\n"),
                   locked["patch"]["sha256"], "value.patch (LF)")
    cache.mkdir(parents=True, exist_ok=True)
    archive = input_bytes(cache, f"bsl-context-{commit}.zip", f"{UPSTREAM}/{commit}",
                          locked["source"]["sha256"], fetch)
    jars = {}
    roles = {"runtime": [], "asm": [], "processor": []}
    for spec in locked["jars"]:
        group, artifact, version = spec["gav"].split(":")
        if not all(re.fullmatch(r"[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*", part)
                   for part in (group, artifact, version)):
            raise ValueError(f"Invalid Maven coordinate: {spec['gav']}")
        filename = f"{artifact}-{version}.jar"
        if filename in jars:
            raise ValueError(f"Duplicate Maven JAR name: {filename}")
        url = f"{MAVEN}/{group.replace('.', '/')}/{artifact}/{version}/{filename}"
        jars[filename] = input_bytes(cache, filename, url, spec["sha256"], fetch)
        roles[spec["role"]].append(out / "lib" / filename)
    (asm,) = roles["asm"]
    (lombok,) = roles["processor"]
    with zipfile.ZipFile(io.BytesIO(jars[asm.name])) as spring:
        spring.getinfo("org/springframework/asm/ClassReader.class")
    files = source_files(archive, commit)
    target = SOURCE_PREFIX + PATCH_TARGET
    files[target] = apply_value(files[target], patch, locked["patch"])
    javac, javac_version = jdk_program("JDK21_HOME", "javac", r"^javac 21(?:[.\s+]|$)")
    java, java_version = jdk_program("JDK25_HOME", "java", r'^.*version "25\.0\.2"')

    out.mkdir(parents=True, exist_ok=False)
    source = out / "src"
    (out / "LICENSE.md").write_bytes(files.pop("LICENSE.md"))
    for name, data in files.items():
        path = source / name.removeprefix(SOURCE_PREFIX)
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("xb") as stream:
            stream.write(data)
    (source / "lombok.config").write_bytes(b"config.stopBubbling = true\n")
    (out / "lib").mkdir()
    for name, data in jars.items():
        (out / "lib" / name).write_bytes(data)
    return Model(out, source, out / "classes", javac, java, javac_version, java_version,
                 tuple(roles["runtime"]), asm, lombok)


def compile_model(model: Model) -> None:
    """Compile the staged common model, including any later P2 source additions."""
    out = model.work_dir
    sources = sorted(p.relative_to(out).as_posix() for p in model.source_dir.rglob("*.java"))
    if not sources:
        raise ValueError("No Java sources")
    args = out / "javac.sources"
    with args.open("x", encoding="utf-8", newline="\n") as stream:
        stream.writelines(f'"{p}"\n' for p in sources)
    model.classes_dir.mkdir()
    cp = os.pathsep.join(str(p.relative_to(out))
                         for p in (model.lombok_jar, model.asm_jar, *model.runtime_jars))
    subprocess.run(
        [model.javac, "-encoding", "UTF-8", "--release", "21", "-proc:full",
         "-sourcepath", model.source_dir.relative_to(out), "-cp", cp,
         "-processorpath", model.lombok_jar.relative_to(out),
         "-d", model.classes_dir.relative_to(out), "@" + args.name],
        cwd=out, env=java_environment(), check=True, timeout=180,
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", required=True, type=Path, help="external verified download cache")
    parser.add_argument("--out", required=True, type=Path, help="new external build directory")
    args = parser.parse_args()
    try:
        model = stage_model(args.cache, args.out)
        compile_model(model)
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        print(f"prepare: {error}", file=sys.stderr)
        return 1
    metadata = {
        "javac": model.javac_version,
        "java": model.java_version,
        "sources": len(list(model.source_dir.rglob("*.java"))),
        "classes": len(list(model.classes_dir.rglob("*.class"))),
        "output": str(model.work_dir),
    }
    manifest = json.dumps(metadata, indent=2)
    (model.work_dir / "build.json").write_text(manifest + "\n", encoding="utf-8")
    print(manifest)
    return 0


if __name__ == "__main__":
    sys.exit(main())
