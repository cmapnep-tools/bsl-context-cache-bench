"""Assemble the reproducible V1b common model on top of P1 prepare.py.

P2 boundary: P1 prepare.stage_model(cache, out) -> augment its fresh source_dir ->
compile_model(model) once -> Serializable/UID transform of the fixed 26 classes ->
isolated Graph order check.
No network, no old paths, no benchmark artifacts.
"""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

import prepare
from prepare import Model, verify


def need(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


ROOT = Path(__file__).resolve().parent
V1B = ROOT / "v1b"
PKG = Path("com/github/_1c_syntax/bsl/context")
PLATFORM = PKG / "platform"
GRAPH_ORDER_SOURCE = V1B / PLATFORM / "GraphOrderCheck.java"

PINNED = {
    V1B / "Transform.java": "84a90b4be6dfd6a07b34e5c3279e95b5e0445322aea199f667ca56f3e1b29108",
    V1B / "common-model.patch": "c67287a91526200cad58c68e72696fe2b1a9d3e3d7990b1332784f1e7c6b9a95",
    V1B / "com/github/_1c_syntax/bsl/context/platform/PrelinkSnapshotCodec.java":
        "a25a058397157cfdb4643a3492530578818d85e5cf6d554851da0136609d8ce7",
    V1B / "com/github/_1c_syntax/bsl/context/platform/PrelinkSnapshotWire.java":
        "4c816310cfabbc5c1171eca458626fc464dbe2c9c921e5530dc6a494f5a67183",
    V1B / "com/github/_1c_syntax/bsl/context/platform/PairBench.java":
        "73991b320e62c0cf1bae8a77482365441bbb64cb9889c9a470d4e7dcbc15ed54",
    V1B / "com/github/_1c_syntax/bsl/context/platform/Graph.java":
        "2ab3be622dea81045cf1d84cca64f194751457eb74ad989b7a4d5b550f31016c",
    GRAPH_ORDER_SOURCE: "2ff8af91e2e539829b1923b1f181976d86fc056d202bfa4793b9fe47a5c2ee7a",
}

# name in common-model.patch -> (relative staged source path, before SHA-256, after SHA-256)
PATCH_FILES = {
    "PlatformContextGrabber.java": (
        PKG / "PlatformContextGrabber.java",
        "a01f0816608d79a77769b1b6f30a23ac7f01e7d4523a5c3423805445434f5a90",
        "3336b9180ba3f01d5661e304bac158b21e305680a96351d4192a8d78fd251eba",
    ),
    "PlatformContextCollection.java": (
        PLATFORM / "PlatformContextCollection.java",
        "0c72459eb8594b6bdc427d6b1c314b28c98a4d38e628ef5a85d6fa13cc580886",
        "de4036c358f9b9aea2be462901c67891bf429a4b61792bf8fc35c64833895036",
    ),
    "PlatformContextMethod.java": (
        PLATFORM / "PlatformContextMethod.java",
        "65ed5d3425204c8f25b1a22213e6b015f49ab2db561a8cf12f2cd1058fcdd04d",
        "a5392938ebca6277f244b3b5e7cf38d113e9a931e8f8c63d154ef96977ab1523",
    ),
    "PlatformContextProperty.java": (
        PLATFORM / "PlatformContextProperty.java",
        "0d8801d58ec308e9acbd943dab3e37912ead1f7d3561fe810fa4956993f744ca",
        "5c8f5e468aa545ec45b2af72983cd060444706af19b73fe551e48bdedbd3aad0",
    ),
    "PlatformContextFormParameter.java": (
        PLATFORM / "PlatformContextFormParameter.java",
        "d47eefd827147893a99a3f51275546734fdc2ff022f2aca602a564f824138d18",
        "14277c7bea033992077af28c6fccb36bf562d284c181428ce293339c0d14c9de",
    ),
    "PlatformContextSignatureParameter.java": (
        PLATFORM / "PlatformContextSignatureParameter.java",
        "7296ad4fc2e083150cf5563a46868668d7b7c073db437287274f2b2445ba7cb1",
        "dbe4fddf50d778034a1dda9a9c25567c87b00ad567ee76555f8f778277540114",
    ),
    "PlatformQueryTableField.java": (
        PLATFORM / "PlatformQueryTableField.java",
        "f8ba3224f5a411e257a43b0edbd9f229a520083b70da199adc693392a1159e41",
        "0bcf39a76f03e0eb03eb860b4acfef69c7bf48c1fdce9918e3441116e0e97521",
    ),
    "PlatformQueryTableParameter.java": (
        PLATFORM / "PlatformQueryTableParameter.java",
        "e14deacffc44b703efcfcf87249631d0d812a6a238070c1daf5dcf08d68249a7",
        "ebe77997f8d94f745aaed176d45ff1ac6be6ce7450cb0f5dad0f66b6a04dab73",
    ),
    "PlatformQueryParameter.java": (
        PLATFORM / "PlatformQueryParameter.java",
        "4a4bf37ee5efb7233b9363a4a271e61dfe7a6faf6462f68080c681c0bc433456",
        "502938e25deb0588ab1e25afdc900dfa378eaa4ed8a2c111709da4586dc7f05d",
    ),
}

# Fixed 26-class serde set, in its recorded order.
MODEL_CLASSES = (
    "com/github/_1c_syntax/bsl/context/api/ContextName",
    "com/github/_1c_syntax/bsl/context/api/LanguageKeywordSnippet",
    "com/github/_1c_syntax/bsl/context/platform/EnAttachments",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextCollection",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextConstructor",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextEnum",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextEnumValue",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextEvent",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextFormParameter",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextMethod",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextMethodSignature",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextProperty",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextProvider",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextSignatureParameter",
    "com/github/_1c_syntax/bsl/context/platform/PlatformContextType",
    "com/github/_1c_syntax/bsl/context/platform/PlatformGlobalContext",
    "com/github/_1c_syntax/bsl/context/platform/PlatformLanguageKeyword",
    "com/github/_1c_syntax/bsl/context/platform/PlatformQueryContextProvider",
    "com/github/_1c_syntax/bsl/context/platform/PlatformQueryElement",
    "com/github/_1c_syntax/bsl/context/platform/PlatformQueryParameter",
    "com/github/_1c_syntax/bsl/context/platform/PlatformQueryTable",
    "com/github/_1c_syntax/bsl/context/platform/PlatformQueryTableField",
    "com/github/_1c_syntax/bsl/context/platform/PlatformQueryTableParameter",
    "com/github/_1c_syntax/bsl/context/platform/internal/PlatformContextStorage",
    "com/github/_1c_syntax/bsl/context/platform/primitive/ArbitraryType",
    "com/github/_1c_syntax/bsl/context/platform/primitive/PrimitivePlaceholderType",
)

STAGED_SOURCES = {
    V1B / "Transform.java": "Transform.java",
    V1B / "com/github/_1c_syntax/bsl/context/platform/PrelinkSnapshotCodec.java":
        PLATFORM / "PrelinkSnapshotCodec.java",
    V1B / "com/github/_1c_syntax/bsl/context/platform/PrelinkSnapshotWire.java":
        PLATFORM / "PrelinkSnapshotWire.java",
    V1B / "com/github/_1c_syntax/bsl/context/platform/PairBench.java":
        PLATFORM / "PairBench.java",
    V1B / "com/github/_1c_syntax/bsl/context/platform/Graph.java":
        PLATFORM / "Graph.java",
}


def verify_inputs() -> None:
    for path, digest in PINNED.items():
        verify(path.read_bytes(), digest, str(path.relative_to(ROOT)))


def apply_hunks(before: list[bytes], lines: list[bytes], name: str) -> list[bytes]:
    after: list[bytes] = []
    cursor = 0
    i = 0
    while i < len(lines):
        header = re.match(rb"@@ -(\d+),(\d+) \+(\d+),(\d+) @@", lines[i])
        need(header is not None, f"{name}: unexpected patch hunk")
        old_at, old_count, new_at, new_count = map(int, header.groups())
        start = old_at - 1
        need(cursor <= start <= len(before), f"{name}: invalid patch offset")
        after.extend(before[cursor:start])
        need(len(after) == new_at - 1, f"{name}: invalid patched offset")
        cursor = start
        added = 0
        i += 1
        while i < len(lines) and not lines[i].startswith(b"@@ "):
            op, content = lines[i][:1], lines[i][1:]
            if op in (b" ", b"-"):
                need(cursor < len(before) and before[cursor] == content,
                     f"{name}: patch context does not match")
                cursor += 1
            if op in (b" ", b"+"):
                after.append(content)
                added += 1
            need(op in (b" ", b"-", b"+"), f"{name}: unexpected patch line")
            i += 1
        need((cursor - start, added) == (old_count, new_count), f"{name}: invalid hunk length")
    after.extend(before[cursor:])
    return after


def apply_common_model(source_dir: Path) -> None:
    patch = verify((V1B / "common-model.patch").read_bytes(), PINNED[V1B / "common-model.patch"],
                   "v1b/common-model.patch")
    lines = patch.replace(b"\r\n", b"\n").splitlines(keepends=True)
    sections: list[tuple[str, list[bytes]]] = []
    i = 0
    while i < len(lines):
        need(lines[i].startswith(b"--- value/"), "Unexpected patch source header")
        name = lines[i][len(b"--- value/"):].strip().decode("ascii")
        need(i + 1 < len(lines) and lines[i + 1] == b"+++ lab/" + name.encode("ascii") + b"\n",
             f"Unexpected patch target header: {name}")
        i += 2
        body: list[bytes] = []
        while i < len(lines) and not lines[i].startswith(b"--- value/"):
            body.append(lines[i])
            i += 1
        need(body and name not in dict(sections), f"Duplicate or empty patch section: {name}")
        need(name in PATCH_FILES, f"Unexpected patch target: {name}")
        sections.append((name, body))
    need({name for name, _ in sections} == set(PATCH_FILES), "common-model.patch section mismatch")
    for name, body in sections:
        rel, before_sha, after_sha = PATCH_FILES[name]
        path = source_dir / rel
        before = verify(path.read_bytes(), before_sha, f"{name} before common-model.patch")
        after = b"".join(apply_hunks(before.splitlines(keepends=True), body, name))
        verify(after, after_sha, f"{name} after common-model.patch")
        path.write_bytes(after)


def augment_sources(model: Model) -> None:
    apply_common_model(model.source_dir)
    for source, relative in STAGED_SOURCES.items():
        data = verify(source.read_bytes(), PINNED[source], str(source.relative_to(ROOT)))
        target = model.source_dir / relative
        need(not target.exists(), f"Staged file already exists: {target}")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)


def transform_classes(model: Model) -> list[str]:
    cp = os.pathsep.join((str(model.classes_dir), str(model.asm_jar)))
    result = subprocess.run(
        [str(model.java), "-cp", cp, "Transform", str(model.classes_dir)],
        cwd=model.work_dir, env=prepare.java_environment(), capture_output=True,
        text=True, encoding="utf-8", timeout=120,
    )
    need(result.returncode == 0, f"Transform failed ({result.returncode}): {result.stderr}")
    lines = result.stdout.splitlines()
    need(lines == [f"SERIALIZABLE {name}" for name in MODEL_CLASSES],
         "Transform output does not match the fixed 26-class model set")
    return lines


def runtime_classpath(model: Model) -> str:
    """Classpath for P3 JVMs: transformed common classes first, then pinned runtime JARs."""
    return os.pathsep.join(map(str, (model.classes_dir, *model.runtime_jars)))


def check_graph_order(model: Model) -> None:
    data = verify(GRAPH_ORDER_SOURCE.read_bytes(), PINNED[GRAPH_ORDER_SOURCE],
                  str(GRAPH_ORDER_SOURCE.relative_to(ROOT)))
    test_classes = model.work_dir / "test-classes"
    test_classes.mkdir()
    source = test_classes / GRAPH_ORDER_SOURCE.name
    source.write_bytes(data)
    env = prepare.java_environment()
    subprocess.run(
        [model.javac, "-encoding", "UTF-8", "--release", "21", "-proc:none",
         "-cp", str(model.classes_dir), "-d", str(test_classes), str(source)],
        cwd=model.work_dir, env=env, check=True, timeout=120,
    )
    cp = os.pathsep.join(map(str, (model.classes_dir, test_classes)))
    result = subprocess.run(
        [model.java, "-cp", cp, "com.github._1c_syntax.bsl.context.platform.GraphOrderCheck"],
        cwd=model.work_dir, env=env, capture_output=True, text=True, encoding="utf-8", timeout=120,
    )
    need(result.returncode == 0, f"GraphOrderCheck failed ({result.returncode}): {result.stderr}")
    need(result.stdout.splitlines() == ["GRAPH_ORDER_CHECK,OK"],
         f"Unexpected GraphOrderCheck output: {result.stdout!r}")


def build_model(cache: Path, out: Path, fetch: bool = True) -> Model:
    verify_inputs()
    model = prepare.stage_model(cache, out, fetch)
    augment_sources(model)
    prepare.compile_model(model)
    transform_classes(model)
    check_graph_order(model)
    metadata = {
        "javac": model.javac_version,
        "java": model.java_version,
        "sources": len(list(model.source_dir.rglob("*.java"))),
        "classes": len(list(model.classes_dir.rglob("*.class"))),
        "transform": len(MODEL_CLASSES),
        "output": str(model.work_dir),
    }
    (model.work_dir / "build.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
    return model


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", required=True, type=Path, help="external verified download cache")
    parser.add_argument("--out", required=True, type=Path, help="new external build directory")
    args = parser.parse_args()
    try:
        model = build_model(args.cache, args.out)
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        print(f"model_v1b: {error}", file=sys.stderr)
        return 1
    print("GRAPH_ORDER_CHECK,OK")
    print((model.work_dir / "build.json").read_text(encoding="utf-8"), end="")
    return 0


if __name__ == "__main__":
    sys.exit(main())
