#!/usr/bin/env python3
"""Retry only Maven Central dependency HTTP 429; never ordinary compiler/test failures.

Gradle's terse console output does not include the exception URL for Robolectric.
For those failures inspect every fresh XML report failure and reconcile the exact
failed test names/count with the console. Missing or ambiguous evidence fails closed.
"""
import argparse
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

DELAYS = (60, 180, 600)
MAVEN = r"https://(?:repo1\.maven\.org|repo\.maven\.apache\.org)/maven2/"
HTTP_STATUS = re.compile(r"(?:HTTP(?: response)?(?: status)?(?: code)?|status code)[: ]+([1-5]\d{2})\b", re.I)
CENTRAL_429 = re.compile(r"Could not (?:GET|HEAD) '" + MAVEN +
                         r"[^']+'\. Received status code 429 from server: Too Many Requests")
ROBO_429 = re.compile(r"HTTP response code:\s*429\s+for URL:\s*" + MAVEN +
                       r"org/robolectric/android-all-instrumented/[^\s'<>]+\.jar(?:\s|$)", re.I)
FAILED_TASK = re.compile(r"(?m)^> Task (\S+) FAILED\s*$")
FAILED_TEST = re.compile(r"(?m)^([^\s>][^\n]*?) > ([^\n]*?) FAILED\s*$")
COUNTS = re.compile(r"(\d+) tests? completed,\s*(\d+) failed")
ORDINARY = re.compile(
    r"(?im)^(?:[^\n]*\.java:\d+: error:|e: .*|[^\n]*Compilation (?:failed|error)\b|"
    r"[^\n]*Lint found (?:fatal )?errors\b|[^\n]*OutOfMemoryError\b)"
    r"|\b(?:Could not find|No matching variant|PKIX path building failed|UnknownHostException|"
    r"ConnectException|SocketTimeoutException|Connection refused|Could not parse (?:POM|module metadata))\b"
)


def verified_xml_failures(directory, start_ns):
    """Fresh, ordinary Gradle JUnit XML; every failure must be the exact 429 cause."""
    if directory is None:
        return None
    try:
        reports = sorted(Path(directory).glob("TEST-*.xml"))
        if not reports:
            return None
        failures = []
        for report in reports:
            if report.stat().st_mtime_ns < start_ns or report.stat().st_size > 64 * 1024 * 1024:
                return None
            root = ET.parse(report).getroot()
            if root.tag != "testsuite":
                return None
            cases = root.findall("testcase")
            failed = [case for case in cases if case.findall("failure") or case.findall("error")]
            if int(root.get("errors", "0")) != 0 or int(root.get("failures", "-1")) != len(failed):
                return None
            for case in failed:
                nodes = case.findall("failure")
                if len(nodes) != 1 or case.findall("error"):
                    return None
                node = nodes[0]
                body = node.get("message", "") + "\n" + (node.text or "")
                if (node.get("type") != "java.lang.AssertionError" or
                        "Failed to fetch maven artifact org.robolectric:android-all-instrumented:" not in body or
                        "MavenArtifactFetcher" not in body or not ROBO_429.search(body) or
                        any(code != "429" for code in HTTP_STATUS.findall(body)) or ORDINARY.search(body)):
                    return None
                clazz, name = case.get("classname"), case.get("name")
                if not clazz or not name:
                    return None
                failures.append((clazz, name))
        if len(failures) != len(set(failures)):
            return None
        return sorted(failures)
    except (OSError, ET.ParseError, ValueError):
        return None


def retryable(log, directory=None, start_ns=0):
    if not log or ORDINARY.search(log):
        return False
    if any(code != "429" for code in HTTP_STATUS.findall(log)):
        return False
    tasks = FAILED_TASK.findall(log)
    if len(tasks) > 1 or log.count("* What went wrong:") != 1:
        return False
    multiple = re.search(r"Build completed with (\d+) failures", log)
    if multiple and int(multiple.group(1)) != 1:
        return False
    if "FAILURE: Build failed with an exception." not in log:
        return False

    # Robolectric setup failure: console names/count + complete current-attempt XML
    # evidence must agree. A genuine assertion mixed with dependency failures is fatal.
    failed = FAILED_TEST.findall(log)
    counts = COUNTS.findall(log)
    if failed or counts or "There were failing tests" in log:
        if not failed or len(counts) != 1 or int(counts[0][1]) != len(failed):
            return False
        if len(tasks) != 1 or not tasks[0].endswith("UnitTest"):
            return False
        expected_dir = tasks[0].split(":")[-1]
        if directory is None or Path(directory).name != expected_dir:
            return False
        verified = verified_xml_failures(directory, start_ns)
        return verified is not None and verified == sorted(failed)

    # A Gradle dependency resolution failure without test execution.
    if not re.search(r"Could not resolve all (?:artifacts|files|dependencies)", log):
        return False
    requests = [line for line in log.splitlines() if re.search(r"Could not (?:GET|HEAD) ", line)]
    return bool(requests) and all(CENTRAL_429.search(line) for line in requests)


def run_once(command):
    started = time.time_ns()
    output = []
    size = 0
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, errors="replace", bufsize=1) as process:
        for line in process.stdout:
            print(line, end="", flush=True)
            size += len(line)
            if size <= 64 * 1024 * 1024:
                output.append(line)
        status = process.wait()
    if status < 0:
        status = 128 - status
    return status, "".join(output) if size <= 64 * 1024 * 1024 else None, started


def run(command, directory=None, runner=run_once, sleeper=time.sleep):
    for attempt in range(len(DELAYS) + 1):
        status, log, started = runner(command)
        if status == 0 or attempt == len(DELAYS) or not retryable(log, directory, started):
            return status
        delay = DELAYS[attempt]
        print(f"Verified Maven Central dependency HTTP 429; retry {attempt + 1}/3 in {delay}s.", flush=True)
        sleeper(delay)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--test-results", type=Path)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command[1:] if args.command and args.command[0] == "--" else args.command
    if not command:
        parser.error("missing Gradle command")
    if args.test_results and not re.fullmatch(
            r"app/build/test-results/test(?:Kosher|Plus|Pro|Gefilte)DebugUnitTest", args.test_results.as_posix()):
        parser.error("unexpected test-results path")
    sys.exit(run(command, args.test_results))


if __name__ == "__main__":
    main()
