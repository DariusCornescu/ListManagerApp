"""Check that R8 left in the release APK everything that is only reached by reflection or JNI.

    ./gradlew assembleRelease
    python tools/check_release_shrink.py

What must be present is read from the Kotlin sources, the APK's manifest and its native libraries,
so new endpoints, DTOs, operations, workers and view models are covered without editing this file.
An endpoint that no code calls may be removed; those are listed.
Build with the Firebase settings given (dummy values will do), or R8 removes the update check.
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCES = ROOT / "app/src/main/java/com/darius/listmanager"
PACKAGE = "Lcom/darius/listmanager/"
DEFAULT_APK = ROOT / "app/build/outputs/apk/release/app-release-unsigned.apk"
NATIVE = 0x100
INTERFACE = 0x200


class Member:
    def __init__(self, name: str):
        self.name, self.type, self.access = name, "", 0


class Class:
    def __init__(self):
        self.access = 0
        self.fields: list[Member] = []
        self.methods: list[Member] = []
        # ("field" or "method", name) -> {annotation type: its dexdump line}
        self.annotations: dict[tuple[str, str], dict[str, str]] = {}

    def method(self, name: str, descriptor: str | None = None) -> Member | None:
        return next((m for m in self.methods
                     if m.name == name and descriptor in (None, m.type)), None)


def parse_dexdump(text: str, classes: dict[str, Class]) -> None:
    """Reads `dexdump -a`, where a class's annotations come before the class itself."""
    annotations: dict[tuple[str, str], dict[str, str]] = {}
    current = member = key = None
    members = None
    for line in text.splitlines():
        if re.match(r"Class #\d+ annotations:", line):
            annotations, current, key = {}, None, None
        elif line.startswith("Annotations on "):
            found = re.match(r"Annotations on (field|method) #\d+ '([^']+)'$", line)
            key = (found[1], found[2]) if found else None
        elif key and line.startswith("  VISIBILITY_"):
            annotations.setdefault(key, {})[line.split()[1]] = line
        elif found := re.match(r"  Class descriptor  : '(.+)'", line):
            current = classes[found[1]] = Class()
            current.annotations, annotations, members = annotations, {}, None
        elif current is None:
            continue
        elif line.startswith(("  Static fields", "  Instance fields")):
            members = current.fields
        elif line.startswith(("  Direct methods", "  Virtual methods")):
            members = current.methods
        elif found := re.match(r"  Access flags      : 0x([0-9a-f]+)", line):
            current.access = int(found[1], 16)
        elif members is None:
            continue
        elif found := re.match(r"      name          : '(.+)'", line):
            member = Member(found[1])
            members.append(member)
        elif member and (found := re.match(r"      type          : '(.+)'", line)):
            member.type = found[1]
        elif member and (found := re.match(r"      access        : 0x([0-9a-f]+)", line)):
            member.access = int(found[1], 16)


def generic_signature(owner: Class, kind: str, name: str) -> str:
    """The signature's text; dexdump prints it as quoted pieces, joined here."""
    line = owner.annotations.get((kind, name), {}).get("Ldalvik/annotation/Signature;", "")
    return "".join(re.findall(r'"([^"]*)"', line))


def sdk_tool(name: str) -> str:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    properties = ROOT / "local.properties"
    if properties.exists():
        found = re.search(r"^sdk\.dir=(.+)$", properties.read_text(), re.MULTILINE)
        if found:
            sdk = found[1].strip().replace("\\:", ":").replace("\\\\", "\\")
    tools = sorted(Path(sdk or "").glob(f"build-tools/*/{name}*"),
                   key=lambda p: [int(n) for n in re.findall(r"\d+", p.parent.name)])
    if not tools:
        sys.exit(f"{name} not found: set ANDROID_HOME or sdk.dir in local.properties")
    return str(tools[-1])


def run(*command: str) -> str:
    return subprocess.run(command, check=True, capture_output=True).stdout.decode("utf-8", "replace")


def declarations(source: str, keyword: str) -> list[tuple[str, str]]:
    """(class name, constructor parameters) for every `<keyword> Name(...)` in the source."""
    result = []
    for found in re.finditer(rf"\b{keyword}\s+(\w+)\s*\(", source):
        depth, end = 1, found.end()
        while depth:
            depth += {"(": 1, ")": -1}.get(source[end], 0)
            end += 1
        result.append((found[1], source[found.end():end - 1]))
    return result


def check(apk: Path) -> tuple[list[str], dict[str, int], list[str]]:
    classes: dict[str, Class] = {}
    natives: dict[str, bytes] = {}
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as folder:
        for name in archive.namelist():
            if re.fullmatch(r"classes\d*\.dex", name):
                parse_dexdump(run(sdk_tool("dexdump"), "-a", archive.extract(name, folder)), classes)
            elif re.fullmatch(r"lib/arm64-v8a/lib(onnxruntime4j_jni|hftokenizer)\.so", name):
                natives[name.rsplit("/", 1)[1]] = archive.read(name)
    manifest = run(sdk_tool("aapt2"), "dump", "xmltree", "--file", "AndroidManifest.xml", str(apk))
    sources = {p: p.read_text(encoding="utf-8") for p in SOURCES.rglob("*.kt")}

    problems: list[str] = []
    unused: list[str] = []
    all_code = "\n".join(sources.values())
    counts: dict[str, int] = {}

    def present(descriptor: str, kind: str) -> Class | None:
        counts[kind] = counts.get(kind, 0) + 1
        if descriptor not in classes:
            problems.append(f"{kind}: {descriptor} is missing")
        return classes.get(descriptor)

    def constructor(descriptor: str, signature: str | None, kind: str) -> None:
        found = present(descriptor, kind)
        if found and not found.method("<init>", signature):
            problems.append(f"{kind}: {descriptor} lost its constructor {signature or ''}")

    def fields(descriptor: str, parameters: str, kind: str, signatures: bool) -> None:
        found = present(descriptor, kind)
        if not found:
            return
        kept = {f.name for f in found.fields}
        for name, declared in re.findall(r"\bval\s+(\w+)\s*:\s*([\w.]+\s*<?)", parameters):
            if name not in kept:
                problems.append(f"{kind}: {descriptor} lost the field {name}")
            elif (signatures and declared.endswith("<")
                    and "<" not in generic_signature(found, "field", name)):
                problems.append(f"{kind}: {descriptor}.{name} lost its generic signature")

    # Retrofit: every endpoint with its HTTP annotation and generic signature.
    for path, source in sources.items():
        for found in re.finditer(r"\binterface\s+(\w+Api)\s*\{", source):
            body = source[found.end():source.find("\n}" if path.name.endswith("Api.kt") else "\n    }",
                                                  found.end())]
            descriptor = f"{PACKAGE}network/{found[1]};"
            if path.stem != found[1]:
                descriptor = f"{PACKAGE}network/{path.stem}${found[1]};"
            interface = classes.get(descriptor)
            endpoints = re.findall(
                r"@(GET|POST|PUT|PATCH|DELETE)\b[^\n]*\n\s*(?:suspend\s+)?fun\s+(\w+)", body)
            if not endpoints:
                problems.append(f"Retrofit: no endpoints read from {found[1]}")
            for verb, name in endpoints:
                if not re.search(rf"\.{name}\(", all_code) and not (interface and interface.method(name)):
                    unused.append(f"{found[1]}.{name}")
                    continue
                counts["endpoints"] = counts.get("endpoints", 0) + 1
                if not interface or not interface.method(name):
                    problems.append(f"Retrofit: {found[1]}.{name} is missing")
                    continue
                if f"Lretrofit2/http/{verb};" not in interface.annotations.get(("method", name), {}):
                    problems.append(f"Retrofit: {found[1]}.{name} lost its {verb} annotation")
                # Retrofit reads the body type from Response<T> or Call<T>.
                if not re.search(r"Lretrofit2/(Response|Call)<L",
                                 generic_signature(interface, "method", name)):
                    problems.append(f"Retrofit: {found[1]}.{name} lost its generic signature")

    # Gson: every DTO field and a constructor.
    for name, parameters in declarations(sources[SOURCES / "network/DTOs.kt"], "class"):
        descriptor = f"{PACKAGE}network/{name};"
        fields(descriptor, parameters, "DTOs", signatures=True)
        if descriptor in classes and not classes[descriptor].method("<init>"):
            problems.append(f"DTOs: {name} lost its constructor")

    # kotlinx.serialization: the queued operations and their generated serializers.
    operations = sources[SOURCES / "data/model/PendingOperation.kt"]
    for name, parameters in declarations(operations, "data class"):
        if not re.search(rf"data class {name}\b[^)]*\)\s*:\s*OperationData", operations):
            continue
        descriptor = f"{PACKAGE}data/model/OperationData${name}"
        fields(descriptor + ";", parameters, "operations", signatures=False)
        present(descriptor + "$$serializer;", "serializers")

    # Enums looked up by name at run time must keep every constant.
    for source in sources.values():
        for found_enum in re.finditer(r"enum class (\w+)[^{]*\{([^}]*)\}", source):
            enum, body = found_enum[1], re.sub(r"//.*|/\*.*?\*/", "", found_enum[2])
            if not re.search(rf"\b{enum}\.(valueOf\(|entries\b|values\(\))", all_code):
                continue
            package = re.search(r"^package ([\w.]+)", source, re.MULTILINE)[1].replace(".", "/")
            found = present(f"L{package}/{enum};", "enums")
            names = re.findall(r"\b[A-Z][A-Z0-9_]*\b", body.split(";")[0])
            lost = set(names) - {f.name for f in found.fields} if found else set()
            if lost or not names:
                problems.append(f"enums: {enum} lost {sorted(lost) or 'all its constants'}")

    # Classes the framework or a library creates by name.
    for path, source in sources.items():
        package = "L" + re.search(r"^package ([\w.]+)", source, re.MULTILINE)[1].replace(".", "/")
        for name in re.findall(r"class\s+(\w+)\s*\([^)]*\)\s*:\s*(?:CoroutineWorker|Worker)\b", source):
            constructor(f"{package}/{name};",
                        "(Landroid/content/Context;Landroidx/work/WorkerParameters;)V", "workers")
        for name in re.findall(r"\bclass\s+(\w+ViewModel)\b[^{}]*\)\s*:\s*AndroidViewModel\b", source):
            constructor(f"{package}/{name};", "(Landroid/app/Application;)V", "view models")
    constructor(f"{PACKAGE}data/local/AppDatabase_Impl;", "()V", "Room databases")
    constructor("Landroidx/work/impl/WorkDatabase_Impl;", "()V", "Room databases")
    registrars = re.findall(r'com\.google\.firebase\.components:([\w.$]+)', manifest)
    for name in set(registrars):
        constructor(f"L{name.replace('.', '/')};", "()V", "Firebase registrars")
    if not any("appdistribution" in name for name in registrars):
        problems.append("Firebase: no App Distribution registrar in the manifest")
    present("Lcom/google/firebase/appdistribution/impl/FirebaseAppDistributionImpl;",
            "App Distribution")

    # JNI: what the native libraries look up by name.
    onnx = natives.get("libonnxruntime4j_jni.so", b"")
    looked_up = set(re.findall(rb"ai/onnxruntime/[A-Za-z0-9_$]+", onnx))
    if not looked_up:
        problems.append("JNI: no class names read from the ONNX Runtime library")
    for name in looked_up:
        found = present(f"L{name.decode()};", "ONNX classes")
        if found and not found.access & INTERFACE and not found.method("<init>"):
            problems.append(f"JNI: {name.decode()} lost its constructors")
    tokenizer = present("Lcom/ml/shubham0204/sentence_embeddings/HFTokenizer;", "tokenizer")
    symbols = re.findall(rb"Java_com_ml_shubham0204_sentence_1embeddings_HFTokenizer_(\w+)",
                         natives.get("libhftokenizer.so", b""))
    if tokenizer:
        kept = {m.name for m in tokenizer.methods if m.access & NATIVE}
        # close() is never called, so R8 may drop the method it alone uses.
        for name in {s.decode() for s in symbols} - {"deleteTokenizer"}:
            if name not in kept:
                problems.append(f"JNI: HFTokenizer lost the native method {name}")
        if not symbols:
            problems.append("JNI: no symbols read from the tokenizer library")
    return problems, counts, unused


def main() -> None:
    apk = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_APK
    problems, counts, unused = check(apk)
    print(", ".join(f"{kind}: {count}" for kind, count in counts.items()))
    if unused:
        print("Removed because nothing calls them:", ", ".join(unused))
    for problem in problems:
        print("FAIL", problem)
    print(f"{apk.name}: {len(problems)} problem(s)")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
