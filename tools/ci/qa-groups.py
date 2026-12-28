#!/usr/bin/env python3
"""Exact D-Mail Android QA inventory and test-only reuse guard.

All source/build inputs remain immutable for reuse. Every instrumented method
must belong to exactly one mandatory group, even when a new test is added.
The setup group exercises the existing black-box setup script on every edition.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

EDITION = {"kosher": "Kosher", "plus": "Plus", "pro": "Pro", "gefilte": "Gefilte"}
PACKAGE = "com.shomer.email."
GROUPS = {
    "setup": (),
    "entry-orders": ("OneCopyDeviceTest#oneCopyInAnyOrderAndOneBackLeaves",),
    "entry-routes": (
        "OneCopyDeviceTest#oneBackIsEnoughAfterTheOpenButtonAndTheIcon",
        "OneCopyDeviceTest#oneBackIsEnoughAfterPressingTheNotificationInTheShade",
    ),
    "entry-other": (
        "OneCopyDeviceTest#everyShareOpensAMailWithWhatWasShared",
        "OneCopyDeviceTest#aMailBeingWrittenIsKeptWhicheverWayIsUsed",
        "OneCopyDeviceTest#seeingTheInboxTakesTheNotificationAwayAndLaterMailNotifiesAgain",
        "OneCopyDeviceTest#switchingAccountsDoesNotStackInboxes",
        "OneCopyDeviceTest#scheduledAccountsUpdateWhileReadingAndAfterLeavingWithoutLosingOtherNotice",
    ),
    "keys-main": ("SoftKeySidesDeviceTest#mainActionIsOnTheRightSoftKey",),
    "keys-controls": (
        "SoftKeySidesDeviceTest#deliveryControlsOpenWithKeypadAndPersistWithoutEnablingNotifications",
        "SoftKeySidesDeviceTest#prefetchedUnreadEnvelopeIsVisibleWhenOpeningAccountOffline",
    ),
    "reader-render": ("ReaderMarkup018DeviceTest", "ReaderModeDeviceTest", "ReaderRasterDeviceTest"),
    "reader-nav": ("ReaderCacheNavigationDeviceTest", "ReaderQuoteDeviceTest"),
    "reader-large": ("ReaderLargeMessageDeviceTest",),
    "compose-history": ("ComposeHistoryDeviceTest",),
    "outbox-search": ("OutboxRecoveryDeviceTest", "StructuredSearchDeviceTest"),
}
ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ".github/workflows/android-e2e.yml"
# Treat the standalone setup smoke as the only changeable test harness.
# A change to build, instrumentation, shared shell or inventory is a full QA.
REUSE_ALLOWED_DIFF = {WORKFLOW, "tools/ci/android_smoke.py"}
# One reviewed, exact shell-only fixture repair (not permission to reuse APKs
# after arbitrary shared harness changes). Both shell blob identities are pinned.
KEYPAD_BASE = "fcfdfcb6ad993274fd8eb2e015a54ad0e9955cb5"
KEYPAD_SHELL = "tools/ci/android-e2e.sh"
KEYPAD_SHELL_BEFORE = "4c233f09bf41f9ef2e079a21230fa1c12d7f0eea"
KEYPAD_SHELL_AFTER = "68348e053c497dc3e1186bf798fdbe4b4a3f952d"
KEYPAD_DIFF = {KEYPAD_SHELL, "tools/ci/qa-groups.py", "tools/ci/test-qa-groups.py", "tools/ci/QA-GROUPS.md"}
KEYPAD_GROUPS = {"keys-main", "keys-controls", "outbox-search"}
# Exact two-stage recovery of the first split run. The second repair changes
# only outbox-search execution, preserving the eight proven keypad successes.
FIRST_FULL_RUN = "52330190154"
FIRST_RETEST_RUN = "52332506244"
FIRST_RETEST_SHA = "d338f9086b632626c18388695d33f00ee708e2f4"
ISOLATED_SHELL_AFTER = "3f627e7413236dd6508a8603f60140c8b099fe54"
SHA = re.compile(r"[0-9a-f]{40}")
HEX = re.compile(r"[0-9a-f]{64}")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def inventory(root=ROOT):
    """Strict source audit. Fail rather than silently omit unfamiliar tests."""
    result = {}
    for folder in sorted((root / "app/src").iterdir()):
        if not folder.is_dir() or not (folder.name == "androidTest" or folder.name.endswith("AndroidTest")):
            continue
        # Current source is Kotlin JUnit. A Java test or unfamiliar pattern
        # needs a deliberate inventory extension, rather than being skipped.
        for path in sorted(folder.rglob("*.java")):
            require("@Test" not in path.read_text(), f"Unmapped Java instrumentation: {path}")
        for path in sorted(folder.rglob("*.kt")):
            source = path.read_text()
            annotations = re.findall(r"(?m)^\s*@Test\b", source)
            if not annotations:
                continue
            require(not re.search(r"(?m)^\s*@Ignore\b", source), f"Unexpected ignored instrumentation: {path}")
            pkg = re.search(r"(?m)^package\s+([\w.]+)\s*$", source)
            require(pkg is not None, f"Missing instrumentation package: {path}")
            name = path.stem
            require(re.search(r"\bclass\s+" + re.escape(name) + r"\b", source), f"Unmapped test class: {path}")
            methods = re.findall(r"(?m)^\s*@Test\b\s*(?:\([^)]*\)\s*)?fun\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(", source)
            require(len(methods) == len(annotations) == len(set(methods)),
                    f"Cannot account for every @Test method in {path}")
            cls = pkg.group(1) + "." + name
            require(cls not in result, f"Duplicate/edition-specific instrumentation class: {cls}")
            result[cls] = {f"{cls}#{method}" for method in methods}
    require(result, "No Android instrumentation tests discovered")
    return result


def expand_groups(discovered):
    assigned = set()
    groups = {}
    for group, selectors in GROUPS.items():
        cases = set()
        for selector in selectors:
            full = PACKAGE + selector
            cls, sep, _ = full.partition("#")
            require(cls in discovered, f"Mandatory instrumentation class missing: {cls}")
            members = {full} if sep else discovered[cls]
            require(members <= discovered[cls], f"Mandatory instrumentation method missing: {full}")
            require(not (members & cases), f"Duplicate test inside group {group}: {members & cases}")
            cases |= members
        require(not (cases & assigned), f"Duplicate test across groups: {cases & assigned}")
        require(group == "setup" or cases, f"Empty mandatory instrumentation group: {group}")
        assigned |= cases
        groups[group] = {"selector": ",".join(PACKAGE + name for name in selectors), "cases": sorted(cases)}
    every = set().union(*discovered.values())
    require(assigned == every, f"Unassigned instrumentation methods: {sorted(every - assigned)}")
    return groups


def all_matrix(groups):
    # Interleave the editions, so even a constrained concurrency pool starts
    # all four editions rather than consuming it with a single edition.
    return [{"flavor": flavor, "edition": edition, "group": group}
            for group in groups for flavor, edition in EDITION.items()]


def job_name(row):
    return f"Android 11 / {row['edition']} / {row['group']}"


def check_prior(run, job_response, repository, matrix, changed, keypad_fixture_verified=False):
    require(run.get("status") == "completed" and run.get("conclusion") == "failure",
            "Reuse requires a completed failed full run")
    require(run.get("event") == "workflow_dispatch" and run.get("path") == WORKFLOW,
            "Reuse requires the same manually dispatched full QA workflow")
    require(run.get("head_repository", {}).get("full_name", "").lower() == repository.lower(),
            "Reuse requires the same trusted repository")
    require(run.get("run_attempt") == 1, "Reuse requires an unambiguous first run attempt")
    base = run.get("head_sha", "")
    require(SHA.fullmatch(base), "Missing exact previous source commit")
    permitted = REUSE_ALLOWED_DIFF
    if keypad_fixture_verified:
        require(base == KEYPAD_BASE and KEYPAD_SHELL in changed,
                "Keypad fixture reuse must be the exact reviewed repair")
        permitted = permitted | KEYPAD_DIFF
    unknown = set(changed) - permitted
    require(not unknown, f"APK/test input changed; full QA required: {sorted(unknown)}")
    jobs = job_response.get("jobs", [])
    require(job_response.get("total_count") == len(jobs), "Incomplete previous job inventory")
    named = {job.get("name"): job.get("conclusion") for job in jobs}
    require(len(named) == len(jobs), "Duplicate previous job names")
    expected = {job_name(row) for row in matrix}
    actual = {name for name in named if isinstance(name, str) and name.startswith("Android 11 / ")}
    require(actual == expected, "Previous run did not include the exact full mandatory group matrix")
    require(named.get("Plan mandatory Android 11 groups") == "success", "Previous plan did not pass")
    require(named.get("All mandatory D-Mail groups passed") == "failure", "Previous full aggregate was not a failure")
    require(all(named.get(f"Build / {edition}") == "success" for edition in EDITION.values()),
            "Every original edition build and full unit suite must have passed")
    require(all(named[name] in ("success", "failure") for name in expected),
            "A prior group was canceled, skipped or otherwise unverified")
    retry = [row for row in matrix if named[job_name(row)] == "failure"]
    require(retry, "No failed mandatory groups to retry")
    # Setup is the one group influenced by this script; do not inherit
    # success from a different setup harness. Otherwise only failed groups run.
    if "tools/ci/android_smoke.py" in changed:
        require({row["flavor"] for row in retry if row["group"] == "setup"} == set(EDITION),
                "Setup harness changed but some setup groups passed before; run full QA instead")
    if keypad_fixture_verified:
        required = {(flavor, group) for flavor in EDITION for group in KEYPAD_GROUPS}
        require(required <= {(row["flavor"], row["group"]) for row in retry},
                "Keypad fixture changed but some affected groups previously passed; full QA required")
    return base, retry


def check_first_retest(run, job_response, repository, original_retry, changed, shell_verified):
    require(shell_verified and set(changed) <= KEYPAD_DIFF and KEYPAD_SHELL in changed,
            "Second reuse requires the exact reviewed isolation shell repair")
    require(str(run.get("id")) == FIRST_RETEST_RUN and run.get("head_sha") == FIRST_RETEST_SHA and
            run.get("status") == "completed" and run.get("conclusion") == "failure" and
            run.get("event") == "workflow_dispatch" and run.get("path") == WORKFLOW and
            run.get("run_attempt") == 1 and run.get("head_repository", {}).get("full_name", "").lower() == repository.lower(),
            "First retest identity is not verified")
    jobs = job_response.get("jobs", [])
    named = {job.get("name"): job.get("conclusion") for job in jobs}
    require(job_response.get("total_count") == len(jobs) == len(named), "Incomplete or duplicate retest jobs")
    expected = {job_name(row) for row in original_retry}
    actual = {name for name in named if isinstance(name, str) and name.startswith("Android 11 / ")}
    require(actual == expected, "First retest did not cover every originally failed group")
    require(named.get("Plan mandatory Android 11 groups") == "success" and
            named.get("Verified original D-Mail APKs and failed groups passed") == "failure" and
            named.get("All mandatory D-Mail groups passed") == "skipped" and
            named.get("Build / ${{ matrix.edition }}") == "skipped",
            "First retest original APK proof or aggregate missing")
    required = {(flavor, group) for flavor in EDITION for group in KEYPAD_GROUPS}
    require({(row["flavor"], row["group"]) for row in original_retry} == required,
            "Initial failures are not the exact twelve reviewed groups")
    retry = [row for row in original_retry if row["group"] == "outbox-search"]
    require(all(named[job_name(row)] == ("failure" if row["group"] == "outbox-search" else "success")
                for row in original_retry),
            "First retest had unexpected outcomes; cannot inherit evidence")
    return retry


def sha256(path):
    with path.open("rb") as src:
        digest = hashlib.sha256()
        for chunk in iter(lambda: src.read(1024 * 1024), b""):
            digest.update(chunk)
        return digest.hexdigest()


def package(flavor, commit, output, root=ROOT):
    require(flavor in EDITION and SHA.fullmatch(commit), "Invalid APK provenance")
    app = list((root / "app/build/outputs/apk" / flavor / "debug").glob("*.apk"))
    test = list((root / "app/build/outputs/apk/androidTest" / flavor / "debug").glob("*.apk"))
    require(len(app) == len(test) == 1, "Expected exactly one app and test APK for the edition")
    output.mkdir(parents=True, exist_ok=False)
    for source, name in ((app[0], "app.apk"), (test[0], "test.apk")):
        require(source.is_file() and source.stat().st_size > 0, f"Missing APK: {source}")
        shutil.copyfile(source, output / name)
    (output / "commit.txt").write_text(commit + "\n")
    (output / "flavor.txt").write_text(flavor + "\n")
    (output / "apks.sha256").write_text("".join(
        f"{sha256(output / name)}  {name}\n" for name in ("app.apk", "test.apk")))
    verify(flavor, commit, output)


def verify(flavor, commit, directory):
    require(flavor in EDITION and SHA.fullmatch(commit), "Invalid intended APK provenance")
    expected = {"app.apk", "test.apk", "commit.txt", "flavor.txt", "apks.sha256"}
    require({p.name for p in directory.iterdir()} == expected, "Unexpected shared APK artifact contents")
    require(all((directory / name).is_file() and not (directory / name).is_symlink() for name in expected),
            "Invalid artifact file")
    require((directory / "commit.txt").read_text() == commit + "\n", "APK source commit mismatch")
    require((directory / "flavor.txt").read_text() == flavor + "\n", "APK edition mismatch")
    sums = (directory / "apks.sha256").read_text().splitlines()
    require(len(sums) == 2, "Invalid APK digest manifest")
    for line, name in zip(sums, ("app.apk", "test.apk")):
        digest, separator, filename = line.partition("  ")
        require(separator and HEX.fullmatch(digest) and filename == name, "Invalid APK digest manifest")
        apk = directory / name
        require(apk.stat().st_size > 0 and sha256(apk) == digest, f"Digest mismatch for {name}")


def verify_result(group, text, groups, isolated_class=None):
    expected = set(groups[group]["cases"]) if group != "all" else {
        case for selection in groups.values() for case in selection["cases"]}
    if isolated_class is not None:
        require(group == "outbox-search" and isolated_class in groups[group]["selector"].split(","),
                "Class isolation only applies to both exact outbox-search selectors")
        expected = {case for case in expected if case.startswith(isolated_class + "#")}
    require(expected, "An instrumentation group must contain tests")
    totals = re.findall(r"(?m)^OK \(([0-9]+) tests?\)\s*$", text)
    require(totals == [str(len(expected))], f"Expected successful instrumentation count {len(expected)}")
    # -r emits status bundles; compare exact terminal test identities, not
    # merely an OK count (OK (0 tests) must never be considered success).
    current = {}
    finished = set()
    for line in text.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            current[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            status = int(line.split(": ", 1)[1])
            if status <= 0:
                require(status in (0, -3, -4), f"Instrumentation failure status {status}")
                case = current.get("class", "") + "#" + current.get("test", "")
                require(case in expected and case not in finished, f"Unexpected/repeated test result: {case}")
                finished.add(case)
            current = {}
    require(finished == expected, f"Missing terminal test results: {sorted(expected - finished)}")


def command(*args):
    return subprocess.check_output(args, text=True).strip()


def plan(prior, repository, sha, run_id, scratch, groups, output, root=ROOT):
    require(SHA.fullmatch(sha) and re.fullmatch(r"[0-9]+", run_id), "Invalid current run identity")
    require(command("git", "-C", str(root), "rev-parse", "HEAD") == sha, "Wrong verified checkout")
    matrix = all_matrix(groups)
    base = sha
    source_run = run_id
    if prior:
        require(re.fullmatch(r"[0-9]+", prior) and prior != run_id, "Invalid previous run ID")
        run = json.loads(command("gh", "api", f"repos/{repository}/actions/runs/{prior}"))
        previous = run.get("head_sha", "")
        require(SHA.fullmatch(previous), "Invalid previous source commit")
        subprocess.run(("git", "-C", str(root), "merge-base", "--is-ancestor", previous, sha), check=True)
        changed = [name for name in subprocess.check_output(
            ("git", "-C", str(root), "diff", "--name-only", "-z", previous, sha),
            text=True).split("\0") if name]
        jobs = json.loads(command("gh", "api", f"repos/{repository}/actions/runs/{prior}/jobs?per_page=100"))
        keypad_fixture_verified = False
        if KEYPAD_SHELL in changed and previous == KEYPAD_BASE:
            old = command("git", "-C", str(root), "rev-parse", f"{previous}:{KEYPAD_SHELL}")
            new = command("git", "-C", str(root), "rev-parse", f"{sha}:{KEYPAD_SHELL}")
            keypad_fixture_verified = (old, new) == (KEYPAD_SHELL_BEFORE, KEYPAD_SHELL_AFTER)
        if prior == FIRST_RETEST_RUN and previous == FIRST_RETEST_SHA:
            original = json.loads(command("gh", "api", f"repos/{repository}/actions/runs/{FIRST_FULL_RUN}"))
            original_jobs = json.loads(command("gh", "api", f"repos/{repository}/actions/runs/{FIRST_FULL_RUN}/jobs?per_page=100"))
            require(str(original.get("id")) == FIRST_FULL_RUN and original.get("head_sha") == KEYPAD_BASE,
                    "Original full-run identity mismatch")
            subprocess.run(("git", "-C", str(root), "merge-base", "--is-ancestor", KEYPAD_BASE, previous), check=True)
            first_changed = [name for name in subprocess.check_output(
                ("git", "-C", str(root), "diff", "--name-only", "-z", KEYPAD_BASE, previous),
                text=True).split("\0") if name]
            first_old = command("git", "-C", str(root), "rev-parse", f"{KEYPAD_BASE}:{KEYPAD_SHELL}")
            first_new = command("git", "-C", str(root), "rev-parse", f"{previous}:{KEYPAD_SHELL}")
            base, original_retry = check_prior(original, original_jobs, repository, matrix, first_changed,
                (first_old, first_new) == (KEYPAD_SHELL_BEFORE, KEYPAD_SHELL_AFTER))
            isolated_new = command("git", "-C", str(root), "rev-parse", f"{sha}:{KEYPAD_SHELL}")
            matrix = check_first_retest(run, jobs, repository, original_retry, changed,
                (first_new, isolated_new) == (KEYPAD_SHELL_AFTER, ISOLATED_SHELL_AFTER))
            source_run = FIRST_FULL_RUN
        else:
            base, matrix = check_prior(run, jobs, repository, matrix, changed, keypad_fixture_verified)
            source_run = prior
        # Verify each original edition artifact, including editions whose
        # groups already passed, before inheriting those results.
        for flavor in EDITION:
            target = scratch / flavor
            target.mkdir(parents=True, exist_ok=False)
            subprocess.run(("gh", "run", "download", source_run, "--repo", repository,
                            "--name", "dmail-apks-" + flavor, "--dir", str(target)), check=True)
            verify(flavor, base, target)
    require(matrix, "No required Android groups")
    with output.open("a") as out:
        out.write("matrix=" + json.dumps({"include": matrix}, separators=(",", ":")) + "\n")
        out.write(f"apk_commit={base}\napk_run={source_run}\n")
    print(f"Verified {len(matrix)} mandatory Android groups from {base} (APK run {source_run}).")


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("select")
    p.add_argument("group")
    p = commands.add_parser("verify-result")
    p.add_argument("group")
    p.add_argument("log", type=Path)
    p.add_argument("--class", dest="isolated_class")
    for name in ("package", "verify"):
        p = commands.add_parser(name)
        p.add_argument("flavor")
        p.add_argument("commit")
        p.add_argument("directory", type=Path)
    commands.add_parser("plan")
    args = parser.parse_args()
    if args.command == "package":
        package(args.flavor, args.commit, args.directory)
    elif args.command == "verify":
        verify(args.flavor, args.commit, args.directory)
    else:
        groups = expand_groups(inventory())
        if args.command == "select":
            print(json.dumps(groups[args.group]))
        elif args.command == "verify-result":
            verify_result(args.group, args.log.read_text(), groups, args.isolated_class)
        else:
            env = os.environ
            plan(env.get("PRIOR", ""), env["GITHUB_REPOSITORY"], env["GITHUB_SHA"],
                 env["GITHUB_RUN_ID"], Path(env["RUNNER_TEMP"]) / "prior-apks", groups,
                 Path(env["GITHUB_OUTPUT"]))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError) as error:
        print("D-Mail QA guard:", error, file=sys.stderr)
        sys.exit(1)
