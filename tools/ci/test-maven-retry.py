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
TRY = "* Try:\n> Run with --stacktrace option to get the stack trace.\n\nBUILD FAILED in 1s\n"
REQUEST = "Could not GET 'https://repo.maven.apache.org/maven2/example/a/1/a-1.pom'. Received status code 429 from server: Too Many Requests"
CENTRAL = ("A problem occurred configuring root project 'Fixture'.\n"
           "> Could not resolve all artifacts for configuration ':classpath'.\n"
           "   > " + REQUEST + "\n" + TRY)
# Sanitized copy of the actual Gradle 8.7 failure tree's indentation and
# plugin-portal POM/BOM resolution shape. No external calls in these fixtures.
NESTED_TREE = """A problem occurred configuring root project 'Fixture'.
> Could not resolve all artifacts for configuration ':classpath'.
   > Could not resolve fixture:reflect:1.0.
     Required by:
         project :
      > Could not resolve fixture:reflect:1.0.
         > Could not get resource 'https://repo.maven.apache.org/maven2/fixture/reflect/1.0/reflect-1.0.pom'.
            > Could not HEAD 'https://repo.maven.apache.org/maven2/fixture/reflect/1.0/reflect-1.0.pom'. Received status code 429 from server: Too Many Requests
   > Could not resolve fixture:gradle-plugin:2.0.
     Required by:
         project : > fixture:plugin-marker:2.0
         project : > fixture:other-plugin:2.0 > fixture:plugin-marker:2.0
      > Could not resolve fixture:gradle-plugin:2.0.
         > Could not get resource 'https://repo.maven.apache.org/maven2/fixture/gradle-plugin/2.0/gradle-plugin-2.0.pom'.
            > Could not GET 'https://repo.maven.apache.org/maven2/fixture/gradle-plugin/2.0/gradle-plugin-2.0.pom'. Received status code 429 from server: Too Many Requests
      > Could not resolve fixture:gradle-plugin:2.0.
         > Could not parse POM https://plugins.gradle.org/m2/fixture/gradle-plugin/2.0/gradle-plugin-2.0.pom
            > Could not resolve fixture:plugins-bom:2.0.
               > Could not resolve fixture:plugins-bom:2.0.
                  > Could not get resource 'https://repo.maven.apache.org/maven2/fixture/plugins-bom/2.0/plugins-bom-2.0.pom'.
                     > Could not GET 'https://repo.maven.apache.org/maven2/fixture/plugins-bom/2.0/plugins-bom-2.0.pom'. Received status code 429 from server: Too Many Requests
               > Could not resolve fixture:plugins-bom:2.0.
                  > Could not get resource 'https://plugins.gradle.org/m2/fixture/plugins-bom/2.0/plugins-bom-2.0.pom'.
                     > Could not GET 'https://repo.maven.apache.org/maven2/fixture/plugins-bom/2.0/plugins-bom-2.0.pom'. Received status code 429 from server: Too Many Requests
"""
NESTED = HEADER + NESTED_TREE + TRY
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
            self.assertFalse(retry.retryable(HEADER + CENTRAL.replace(TRY, tail + TRY)))
        self.assertFalse(retry.retryable(HEADER + CENTRAL.replace("repo.maven.apache.org", "example.invalid")))

    def test_nested_parse_wrapper_only_when_all_terminals_are_exact_central_429(self):
        self.assertTrue(retry.retryable(NESTED))
        # A real malformed POM beside a 429, including its exact parse parent,
        # must fail even when every GET/HEAD line elsewhere is a Maven 429.
        sibling = ("      > Could not resolve fixture:gradle-plugin:2.0.\n"
                   "         > Could not parse POM https://plugins.gradle.org/m2/fixture/gradle-plugin/2.0/gradle-plugin-2.0.pom\n"
                   "            > Content is not allowed in prolog.\n")
        parse_leaf = sibling.rsplit("            >", 1)[0]
        for suffix in (sibling, parse_leaf, "   > Could not resolve fixture:missing-cause:1.0.\n",
                       "   > Unknown resolver error.\n",
                       "   > Could not resolve fixture:mixed:1.0.\n      > Unknown terminal cause.\n",
                       "    > " + REQUEST + "\n", "   Required by:\n",
                       "   > Could not find fixture:missing:1.0.\n"):
            self.assertFalse(retry.retryable(HEADER + NESTED_TREE + suffix + TRY), suffix)
        self.assertFalse(retry.retryable(NESTED.replace("429 from server", "503 from server", 1)))
        self.assertFalse(retry.retryable(NESTED.replace("https://repo.maven.apache.org/maven2/fixture/plugins-bom",
                                                        "https://foreign.example/maven2/fixture/plugins-bom", 1)))
        self.assertFalse(retry.retryable(NESTED.replace("Could not GET 'https://repo.maven.apache.org",
                                                        "Could not GET 'https://plugins.gradle.org", 1)))
        self.assertFalse(retry.retryable(NESTED.replace("Could not parse POM", "Could not parse module metadata", 1)))
        self.assertFalse(retry.retryable(NESTED.replace(TRY, "")))  # truncated log
        self.assertFalse(retry.retryable("Could not parse POM unrelated.pom\n" + NESTED))
        self.assertFalse(retry.retryable(NESTED.replace("Received status code 429", "Received status code 404", 1)))
        self.assertFalse(retry.retryable(NESTED.replace("   > Could not resolve fixture:reflect:1.0.",
                                                         "   > Could not resolve fixture:reflect:1.0.\n      malformed cause", 1)))
        self.assertFalse(retry.retryable(NESTED.replace("Could not resolve fixture:reflect:1.0.",
                                                        "Could not compile fixture:reflect:1.0.", 1)))
        self.assertFalse(retry.retryable(NESTED + "Compilation failed\n"))
        self.assertFalse(retry.retryable(NESTED + REQUEST.replace("repo.maven.apache.org", "foreign.example") + "\n"))
        self.assertFalse(retry.retryable(NESTED + "Could not resolve fixture:unknown:1.0.\n"))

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
            self.assertFalse(retry.retryable(TERSE, directory, self.fixture(directory,
                second=TRACE + "Could not parse POM malformed.pom")))
            self.assertFalse(retry.retryable(TERSE + "Could not parse POM malformed.pom", directory,
                self.fixture(directory)))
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
