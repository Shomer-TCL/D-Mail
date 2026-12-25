#!/usr/bin/env python3
"""Host-only fixtures: neither Gradle nor a real delay/network connection is used."""
import importlib.util
import os
import tempfile
import time
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

spec = importlib.util.spec_from_file_location("retry", Path(__file__).with_name("maven-retry.py"))
retry = importlib.util.module_from_spec(spec)
spec.loader.exec_module(retry)
HEADER = "FAILURE: Build failed with an exception.\n* What went wrong:\n"
CENTRAL = "Could not resolve all artifacts for configuration classpath.\n" \
    " > Could not GET 'https://repo.maven.apache.org/maven2/example/a/1/a-1.pom'. Received status code 429 from server: Too Many Requests\n"
TERSE = ("com.example.A > first FAILED\n    java.lang.AssertionError at MavenArtifactFetcher.java:129\n"
         "com.example.B > second FAILED\n    java.lang.AssertionError at MavenArtifactFetcher.java:129\n"
         "330 tests completed, 2 failed, 1 skipped\n> Task :app:testKosherDebugUnitTest FAILED\n"
         + HEADER + "There were failing tests.\n")
TRACE = ("java.lang.AssertionError: Failed to fetch maven artifact org.robolectric:android-all-instrumented:14-robolectric-10818077-i6\n"
         " at org.robolectric.internal.dependency.MavenArtifactFetcher.fetchArtifact(MavenArtifactFetcher.java:129)\n"
         "Caused by: java.io.IOException: Server returned HTTP response code: 429 for URL: https://repo1.maven.org/maven2/"
         "org/robolectric/android-all-instrumented/14-robolectric-10818077-i6/android-all-instrumented-14-robolectric-10818077-i6.jar\n")


class MavenRetryTest(unittest.TestCase):
    def test_gradle_dependency_only(self):
        self.assertTrue(retry.retryable(HEADER + CENTRAL))
        for tail in ("Compilation error\n", "e: Example.kt:3 Unresolved reference\n", "* What went wrong:\n",
                     "Could not GET 'https://foreign.example/maven2/a.pom'. Received status code 429 from server: Too Many Requests\n",
                     "Could not GET 'https://repo1.maven.org/maven2/a.pom'. Received status code 503 from server: Unavailable\n"):
            self.assertFalse(retry.retryable(HEADER + CENTRAL + tail))
        self.assertFalse(retry.retryable(HEADER + CENTRAL.replace("repo.maven.apache.org", "example.invalid")))

    def fixture(self, directory, second=TRACE, stale=False):
        start = time.time_ns()
        for clazz, name, trace in (("com.example.A", "first", TRACE), ("com.example.B", "second", second)):
            report = directory / f"TEST-{clazz}.xml"
            root = ET.Element("testsuite", errors="0", failures="1")
            test = ET.SubElement(root, "testcase", classname=clazz, name=name)
            node = ET.SubElement(test, "failure", type="java.lang.AssertionError")
            node.text = trace
            ET.ElementTree(root).write(report)
            if stale:
                os.utime(report, ns=(start - 1, start - 1))
        return start

    def test_terse_console_requires_every_fresh_matching_xml_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp) / "testKosherDebugUnitTest"
            directory.mkdir()
            self.assertFalse(retry.retryable(TERSE, directory))
            start = self.fixture(directory)
            self.assertTrue(retry.retryable(TERSE, directory, start))
            self.assertFalse(retry.retryable(TERSE.replace("2 failed", "3 failed"), directory, start))
            self.assertFalse(retry.retryable(TERSE.replace("second FAILED", "different FAILED"), directory, start))
            self.assertFalse(retry.retryable(TERSE.replace("testKosherDebugUnitTest", "testPlusDebugUnitTest"), directory, start))
            self.assertFalse(retry.retryable(TERSE, directory, self.fixture(directory, stale=True)))
            self.assertFalse(retry.retryable(TERSE, directory, self.fixture(directory, second="java.lang.AssertionError: app expectation failed")))
            self.assertFalse(retry.retryable(TERSE, directory, self.fixture(directory, second=TRACE.replace("429", "403"))))
            self.assertFalse(retry.retryable(TERSE, directory, self.fixture(directory, second=TRACE.replace("repo1.maven.org", "foreign.example"))))

    def test_exact_backoff_and_exit_status(self):
        calls, delays = [], []
        def run_failure(command):
            calls.append(command)
            return 40 + len(calls), HEADER + CENTRAL, 0
        cmd = ["gradle", "--no-daemon", ":app:assembleRelease"]
        self.assertEqual(44, retry.run(cmd, runner=run_failure, sleeper=delays.append))
        self.assertEqual([cmd] * 4, calls)
        self.assertEqual([60, 180, 600], delays)
        calls.clear()
        delays.clear()
        def recover(command):
            calls.append(command)
            return (0, "BUILD SUCCESSFUL", 0) if len(calls) == 2 else (42, HEADER + CENTRAL, 0)
        self.assertEqual(0, retry.run(cmd, runner=recover, sleeper=delays.append))
        self.assertEqual([cmd, cmd], calls)
        self.assertEqual([60], delays)
        self.assertEqual(23, retry.run(cmd, runner=lambda _: (23, HEADER + "e: Example.kt:3 Error", 0),
                                      sleeper=lambda _: self.fail("compiler errors must not retry")))


if __name__ == "__main__":
    unittest.main()
