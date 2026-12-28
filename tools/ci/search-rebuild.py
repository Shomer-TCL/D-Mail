#!/usr/bin/env python3
"""One exact compiled test-only Search recovery; no release signing material."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import zipfile

spec = importlib.util.spec_from_file_location("qa", Path(__file__).with_name("qa-groups.py"))
qa = importlib.util.module_from_spec(spec)
spec.loader.exec_module(qa)
SECOND_RUN = "52334146211"
SECOND_SHA = "2b24a6d67d597bef798b095f03717eaa9405fe83"
SEARCH = "app/src/androidTest/java/com/shomer/email/StructuredSearchDeviceTest.kt"
SEARCH_BEFORE = "6891a3f491dc36fd4ef144f8df38a265ee7e2718"
SEARCH_AFTER = "d7dca1d2bd93f825547cca04ce4f32df6ad547b7"
CHANGE = {qa.WORKFLOW, SEARCH, "tools/ci/search-rebuild.py", "tools/ci/test-search-rebuild.py"}


def payload(path):
    """Hash every uncompressed entry; only paired JAR signature records differ."""
    with zipfile.ZipFile(path) as z:
        entries = z.infolist()
        names = [entry.filename for entry in entries]
        qa.require(len(names) == len(set(names)), "APK contains duplicate ZIP paths")
        for entry in entries:
            name = entry.filename
            qa.require(name and not name.startswith("/") and "\\" not in name and
                       not any(part in ("", ".", "..") for part in name.rstrip("/").split("/")),
                       "APK contains an invalid ZIP path")
            qa.require(not (entry.flag_bits & 1), "APK contains encrypted entries")
            # APKs have no symlinks; their extraction semantics are not comparable.
            qa.require((entry.external_attr >> 16) & 0o170000 != 0o120000,
                       "APK contains a symbolic link")
        # Exclude only actual v1 signing record sets. APK v2/v3 signing blocks
        # are outside the ZIP entries. Do not exclude other META-INF resources.
        files = set(names)
        signing = set()
        for name in names:
            match = re.fullmatch(r"META-INF/([A-Za-z0-9_-]{1,8})\.SF", name)
            if match:
                blocks = {f"META-INF/{match.group(1)}.{extension}" for extension in ("RSA", "DSA", "EC")} & files
                if len(blocks) == 1 and "META-INF/MANIFEST.MF" in files:
                    signing |= {name, "META-INF/MANIFEST.MF"} | blocks
        result = {}
        for entry in entries:
            if entry.filename in signing:
                continue
            digest = hashlib.sha256()
            with z.open(entry) as src:
                for chunk in iter(lambda: src.read(1024 * 1024), b""):
                    digest.update(chunk)
            result[entry.filename] = digest.hexdigest()
        qa.require({"AndroidManifest.xml", "classes.dex", "resources.arsc"} <= set(result),
                   "APK is missing required manifest/dex/resources payload")
        return result


def compare(original, rebuilt, proof):
    old = payload(original)
    new = payload(rebuilt)
    qa.require(old == new, "App APK runtime payload differs: " +
               repr(sorted(name for name in old.keys() | new.keys() if old.get(name) != new.get(name))))
    proof.write_text(json.dumps({"original_apk_sha256": qa.sha256(original),
                                "rebuilt_apk_sha256": qa.sha256(rebuilt),
                                "unchanged_payload_entries": old}, sort_keys=True, indent=2) + "\n")


def git(*args):
    return qa.command("git", "-C", str(qa.ROOT), *args)


def changed(old, new):
    subprocess.run(("git", "-C", str(qa.ROOT), "merge-base", "--is-ancestor", old, new), check=True)
    return set(subprocess.check_output(("git", "-C", str(qa.ROOT), "diff", "--name-only", "-z", old, new),
                                       text=True).strip("\0").split("\0"))


def run_info(repo, ident):
    run = json.loads(qa.command("gh", "api", f"repos/{repo}/actions/runs/{ident}"))
    jobs = json.loads(qa.command("gh", "api", f"repos/{repo}/actions/runs/{ident}/jobs?per_page=100"))
    qa.require(str(run.get("id")) == ident, "Unexpected run ID")
    return run, jobs


def check_second(run, response, repository, retry):
    qa.require(str(run.get("id")) == SECOND_RUN and run.get("head_sha") == SECOND_SHA and
               run.get("status") == "completed" and run.get("conclusion") == "failure" and
               run.get("event") == "workflow_dispatch" and run.get("path") == qa.WORKFLOW and
               run.get("run_attempt") == 1 and run.get("head_repository", {}).get("full_name", "").lower() == repository.lower(),
               "Second retest identity differs")
    jobs = response.get("jobs", [])
    named = {j.get("name"): j.get("conclusion") for j in jobs}
    qa.require(response.get("total_count") == len(jobs) == len(named), "Incomplete or duplicate second retest records")
    expected = {qa.job_name(row) for row in retry}
    actual = {name for name in named if isinstance(name, str) and name.startswith("Android 11 / ")}
    qa.require(actual == expected and len(expected) == 4 and all(named[name] == "failure" for name in expected),
               "Second retest does not have the exact four failed Search groups")
    qa.require(named.get("Plan mandatory Android 11 groups") == "success" and
               named.get("Verified original D-Mail APKs and failed groups passed") == "failure" and
               named.get("All mandatory D-Mail groups passed") == "skipped" and
               named.get("Build / ${{ matrix.edition }}") == "skipped",
               "Second retest did not prove the original APKs")


def plan():
    env = os.environ
    repo, sha, current_run = (env[k] for k in ("GITHUB_REPOSITORY", "GITHUB_SHA", "GITHUB_RUN_ID"))
    qa.require(repo.lower() == "shomer-tcl/d-mail" and qa.SHA.fullmatch(sha) and git("rev-parse", "HEAD") == sha
               and re.fullmatch(r"[0-9]+", current_run), "Wrong checked-out candidate or repository")
    qa.require(changed(SECOND_SHA, sha) == CHANGE, "Compiled test-only repair has unreviewed source changes")
    qa.require(git("rev-parse", f"{SECOND_SHA}:{SEARCH}") == SEARCH_BEFORE and
               git("rev-parse", f"{sha}:{SEARCH}") == SEARCH_AFTER, "Unexpected Search fixture source")
    qa.require(git("rev-parse", f"{SECOND_SHA}:{qa.KEYPAD_SHELL}") == qa.ISOLATED_SHELL_AFTER,
               "Isolation harness mismatch")
    groups = qa.expand_groups(qa.inventory())
    full, full_jobs = run_info(repo, qa.FIRST_FULL_RUN)
    first, first_jobs = run_info(repo, qa.FIRST_RETEST_RUN)
    second, second_jobs = run_info(repo, SECOND_RUN)
    qa.require(full.get("head_sha") == qa.KEYPAD_BASE, "Original build commit mismatch")
    first_diff = changed(qa.KEYPAD_BASE, qa.FIRST_RETEST_SHA)
    shell_first = git("rev-parse", f"{qa.FIRST_RETEST_SHA}:{qa.KEYPAD_SHELL}")
    shell_original = git("rev-parse", f"{qa.KEYPAD_BASE}:{qa.KEYPAD_SHELL}")
    base, initial_retry = qa.check_prior(full, full_jobs, repo, qa.all_matrix(groups), first_diff,
                                         (shell_original, shell_first) == (qa.KEYPAD_SHELL_BEFORE, qa.KEYPAD_SHELL_AFTER))
    isolated_diff = changed(qa.FIRST_RETEST_SHA, SECOND_SHA)
    retry = qa.check_first_retest(first, first_jobs, repo, initial_retry, isolated_diff,
                                 (shell_first, git("rev-parse", f"{SECOND_SHA}:{qa.KEYPAD_SHELL}")) ==
                                 (qa.KEYPAD_SHELL_AFTER, qa.ISOLATED_SHELL_AFTER))
    check_second(second, second_jobs, repo, retry)
    for flavor in qa.EDITION:
        target = Path(env["RUNNER_TEMP"]) / "original" / flavor
        target.mkdir(parents=True, exist_ok=False)
        subprocess.run(("gh", "run", "download", qa.FIRST_FULL_RUN, "--repo", repo,
                        "--name", f"dmail-apks-{flavor}", "--dir", str(target)), check=True)
        qa.verify(flavor, base, target)
    with Path(env["GITHUB_OUTPUT"]).open("a") as out:
        out.write("matrix=" + json.dumps({"include": retry}, separators=(",", ":")) + "\n")
        out.write(f"apk_commit={sha}\napk_run={current_run}\n")
    print("Verified 40 prior native group successes and four remaining groups; "
          "new matching debug app/test APKs must pass exact runtime payload comparison.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("plan")
    p = sub.add_parser("compare")
    for name in ("original", "rebuilt", "proof"):
        p.add_argument(name, type=Path)
    args = parser.parse_args()
    if args.cmd == "plan":
        plan()
    else:
        compare(args.original, args.rebuilt, args.proof)
