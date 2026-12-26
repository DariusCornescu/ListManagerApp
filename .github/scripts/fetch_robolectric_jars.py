#!/usr/bin/env python3
"""Download the Android jars Robolectric needs, before the tests need them.

Robolectric downloads each one (about 100 to 200 MB) from Maven Central inside the first test
that uses it, without retrying. One refused download then fails every Robolectric test in the
run. This puts the jars listed in .github/robolectric-jars.txt where Robolectric looks first,
with retries and a pinned checksum, so CI can also cache them.

Standard library only.
"""
from __future__ import annotations

import argparse
import hashlib
import shutil
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ARTIFACT = "org/robolectric/android-all-instrumented"
CENTRAL = "https://repo1.maven.org/maven2"
ATTEMPTS = 6


class FetchError(RuntimeError):
    pass


def read_list(text: str) -> list[tuple[str, str]]:
    jars = []
    for number, raw in enumerate(text.splitlines(), start=1):
        line = raw.partition("#")[0].split()
        if not line:
            continue
        if len(line) != 2 or len(line[1]) != 64:
            raise FetchError(f"line {number}: expected '<version> <sha256>', got {raw!r}")
        jars.append((line[0], line[1]))
    return jars


def jar_path(version: str) -> str:
    return f"{ARTIFACT}/{version}/android-all-instrumented-{version}.jar"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def download(url: str, target: Path) -> None:
    with urllib.request.urlopen(url, timeout=60) as response, target.open("wb") as handle:
        shutil.copyfileobj(response, handle)


def fetch(version: str, expected: str, repository: Path, download=download, sleep=time.sleep) -> str:
    """Returns "cached" or "downloaded". The jar appears under its name only once verified."""
    target = repository / jar_path(version)
    if target.exists():
        if sha256(target) == expected:
            return "cached"
        target.unlink()
    target.parent.mkdir(parents=True, exist_ok=True)
    partial = target.with_suffix(".part")
    problem = ""
    for attempt in range(ATTEMPTS):
        if attempt:
            sleep(5 * 2 ** (attempt - 1))
        try:
            download(f"{CENTRAL}/{jar_path(version)}", partial)
        except OSError as error:  # URLError, HTTPError and timeouts
            problem = str(error)
            if isinstance(error, urllib.error.HTTPError) and error.code == 404:
                break
        else:
            if sha256(partial) == expected:
                partial.replace(target)
                return "downloaded"
            problem = "the checksum does not match"
        print(f"{version}: attempt {attempt + 1} failed: {problem}", flush=True)
    partial.unlink(missing_ok=True)
    raise FetchError(f"{version}: {problem}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--list", default=".github/robolectric-jars.txt")
    parser.add_argument("--repository", default=str(Path.home() / ".m2" / "repository"))
    args = parser.parse_args(argv)
    try:
        for version, expected in read_list(Path(args.list).read_text(encoding="utf-8")):
            print(f"{version}: {fetch(version, expected, Path(args.repository))}", flush=True)
    except FetchError as error:
        print(f"::error::{error}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
