#!/usr/bin/env python3
"""Stage one unsigned flavor or validate four exact same-run unsigned artifacts."""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

FLAVORS = {
    "kosher": "com.shomer.email",
    "plus": "com.shomer.email.plus",
    "pro": "com.shomer.email.pro",
    "gefilte": "com.shomer.email.gefilte",
}


def apk_name(flavor):
    return f"app-{flavor}-release-unsigned.apk"


def fail(message):
    raise ValueError(message)


def version(build_file):
    text = Path(build_file).read_text()
    codes = re.findall(r"(?m)^\s*versionCode\s*=\s*(\d+)\s*$", text)
    names = re.findall(r'(?m)^\s*versionName\s*=\s*"([^"]+)"\s*$', text)
    if len(codes) != 1 or len(names) != 1 or not re.fullmatch(r"[\w.+-]+", names[0]):
        fail("Expected exactly one explicit versionCode and versionName in the candidate")
    return codes[0], names[0]


def identity():
    sha = os.environ["GITHUB_SHA"]
    run = os.environ["GITHUB_RUN_ID"]
    if not re.fullmatch(r"[a-f0-9]{40}", sha) or not re.fullmatch(r"\d+", run):
        fail("Invalid workflow SHA/run ID")
    return sha, run


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def inspect(path, flavor, expected_version, aapt, apksigner):
    if not path.is_file() or path.name != apk_name(flavor):
        fail(f"Wrong APK path/name for {flavor}: {path}")
    # Validate the ZIP and reject v1/v2/v3 signature records even if malformed signatures
    # would cause apksigner to exit nonzero. This CI stage must never sign.
    with zipfile.ZipFile(path) as apk:
        if apk.testzip() is not None:
            fail(f"Invalid ZIP payload: {path}")
        if any(re.fullmatch(r"META-INF/[^/]+\.(?:SF|RSA|DSA|EC)", name, re.I) or
               re.fullmatch(r"META-INF/SIG-[^/]+", name, re.I) for name in apk.namelist()):
            fail(f"Unexpected JAR signature in unsigned APK: {path}")
        with path.open("rb") as stream:
            if apk.start_dir >= 16:
                stream.seek(apk.start_dir - 16)
                if stream.read(16) == b"APK Sig Block 42":
                    fail(f"Unexpected APK signing block: {path}")
    verify = subprocess.run([apksigner, "verify", str(path)], capture_output=True, text=True)
    if verify.returncode == 0:
        fail(f"APK unexpectedly signed: {path}")
    badging = subprocess.check_output([aapt, "dump", "badging", str(path)], text=True)
    package = re.search(r"(?m)^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", badging)
    if not package or package.group(1) != FLAVORS[flavor] or package.groups()[1:] != expected_version:
        fail(f"Unexpected package/version for {flavor}: {package.groups() if package else 'missing'}")
    sha, run = identity()
    return {
        "flavor": flavor,
        "package": FLAVORS[flavor],
        "versionCode": expected_version[0],
        "versionName": expected_version[1],
        "apk": path.name,
        "size": path.stat().st_size,
        "sha256": digest(path),
        "head_sha": sha,
        "run_id": run,
    }


def stage(flavor, build_file, aapt, apksigner, out):
    if flavor not in FLAVORS:
        fail(f"Unknown flavor: {flavor}")
    paths = sorted(Path("app/build/outputs/apk").joinpath(flavor, "release").glob("*.apk"))
    if len(paths) != 1:
        fail(f"Expected one release APK for {flavor}, got {paths}")
    info = inspect(paths[0], flavor, version(build_file), aapt, apksigner)
    out = Path(out)
    out.mkdir()
    shutil.copyfile(paths[0], out / info["apk"])
    (out / "manifest.json").write_text(json.dumps(info, indent=2) + "\n")
    print(f"Verified unsigned {flavor}: {info['package']} {info['versionName']} {info['sha256']}")


def validate(build_file, aapt, apksigner, directory):
    expected_version = version(build_file)
    directory = Path(directory)
    expected_dirs = {f"dmail-unsigned-{flavor}" for flavor in FLAVORS}
    if {entry.name for entry in directory.iterdir()} != expected_dirs:
        fail("Expected exactly four distinct edition artifact directories")
    for flavor in FLAVORS:
        artifact = directory / f"dmail-unsigned-{flavor}"
        if not artifact.is_dir() or {entry.name for entry in artifact.iterdir()} != {apk_name(flavor), "manifest.json"}:
            fail(f"Wrong artifact contents for {flavor}")
        embedded = json.loads((artifact / "manifest.json").read_text())
        actual = inspect(artifact / apk_name(flavor), flavor, expected_version, aapt, apksigner)
        if embedded != actual:
            fail(f"Artifact provenance/bytes mismatch for {flavor}")
        print(f"Verified {flavor} for current SHA and run: {actual['sha256']}")


def main():
    try:
        if len(sys.argv) == 7 and sys.argv[1] == "stage":
            stage(*sys.argv[2:])
        elif len(sys.argv) == 6 and sys.argv[1] == "validate":
            validate(*sys.argv[2:])
        else:
            fail("Usage: release-apk.py stage FLAVOR BUILD_FILE AAPT APKSIGNER OUTPUT | validate BUILD_FILE AAPT APKSIGNER DIRECTORY")
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        sys.exit(str(error))


if __name__ == "__main__":
    main()
