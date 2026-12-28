#!/usr/bin/env python3
"""Host-only QA coverage/provenance tests; no Gradle, emulator, or network."""
import copy
import importlib.util
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("qa", Path(__file__).with_name("qa-groups.py"))
qa = importlib.util.module_from_spec(spec)
spec.loader.exec_module(qa)
SHA = "a" * 40
REPO = "Shomer-TCL/D-Mail"


class QaGroupsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.discovered = qa.inventory()
        cls.groups = qa.expand_groups(cls.discovered)
        cls.matrix = qa.all_matrix(cls.groups)

    def prior(self, failures):
        run = {
            "status": "completed", "conclusion": "failure", "event": "workflow_dispatch",
            "path": qa.WORKFLOW, "head_repository": {"full_name": REPO},
            "head_sha": SHA, "run_attempt": 1,
        }
        jobs = [
            {"name": "Plan mandatory Android 11 groups", "conclusion": "success"},
            {"name": "All mandatory D-Mail groups passed", "conclusion": "failure"},
        ] + [{"name": f"Build / {name}", "conclusion": "success"} for name in qa.EDITION.values()]
        jobs += [{"name": qa.job_name(row), "conclusion": "failure" if (row["flavor"], row["group"]) in failures
                  else "success"} for row in self.matrix]
        return run, {"total_count": len(jobs), "jobs": jobs}

    def test_exact_inventory_and_all_editions_in_every_group(self):
        every = set().union(*self.discovered.values())
        assigned = [case for selection in self.groups.values() for case in selection["cases"]]
        self.assertEqual(len(assigned), len(set(assigned)))
        self.assertEqual(set(assigned), every)
        self.assertGreaterEqual(len(self.groups), 11)
        self.assertEqual(len(self.matrix), 4 * len(self.groups))
        self.assertEqual(len({qa.job_name(row) for row in self.matrix}), len(self.matrix))
        for group in self.groups:
            self.assertEqual({row["flavor"] for row in self.matrix if row["group"] == group}, set(qa.EDITION))
        self.assertEqual([row["flavor"] for row in self.matrix[:4]], list(qa.EDITION))
        self.assertTrue(self.groups["reader-large"]["cases"])
        self.assertTrue(self.groups["compose-history"]["cases"])
        self.assertFalse(self.groups["setup"]["cases"])

    def test_missing_new_class_or_method_fails_closed(self):
        missing = dict(self.discovered)
        missing.pop(qa.PACKAGE + "ReaderLargeMessageDeviceTest")
        with self.assertRaises(ValueError):
            qa.expand_groups(missing)
        unassigned = copy.deepcopy(self.discovered)
        unassigned[qa.PACKAGE + "OneCopyDeviceTest"].add(qa.PACKAGE + "OneCopyDeviceTest#newMethod")
        with self.assertRaises(ValueError):
            qa.expand_groups(unassigned)
        unassigned = copy.deepcopy(self.discovered)
        unassigned[qa.PACKAGE + "UnmappedDeviceTest"] = {qa.PACKAGE + "UnmappedDeviceTest#aTest"}
        with self.assertRaises(ValueError):
            qa.expand_groups(unassigned)
        whole_class = copy.deepcopy(self.discovered)
        new = qa.PACKAGE + "ReaderRasterDeviceTest#newExactCoverage"
        whole_class[qa.PACKAGE + "ReaderRasterDeviceTest"].add(new)
        self.assertIn(new, qa.expand_groups(whole_class)["reader-render"]["cases"])

    def test_prior_only_failed_groups_and_complete_original_builds(self):
        failures = {("plus", "reader-nav"), ("gefilte", "keys-main")}
        run, jobs = self.prior(failures)
        base, retry = qa.check_prior(run, jobs, REPO, self.matrix, [qa.WORKFLOW])
        self.assertEqual(base, SHA)
        self.assertEqual({(row["flavor"], row["group"]) for row in retry}, failures)
        for changed in ("app/src/main/java/Any.kt", "app/src/androidTest/java/Any.kt",
                        "app/build.gradle.kts", "tools/ci/android-e2e.sh", "tools/ci/qa-groups.py"):
            with self.assertRaises(ValueError):
                qa.check_prior(run, jobs, REPO, self.matrix, [changed])

    def test_exact_keypad_fixture_reuse_requires_every_affected_edition_group_failed(self):
        failures = {(flavor, group) for flavor in qa.EDITION for group in qa.KEYPAD_GROUPS}
        run, jobs = self.prior(failures)
        run["head_sha"] = qa.KEYPAD_BASE
        changed = sorted(qa.KEYPAD_DIFF)
        with self.assertRaises(ValueError):
            qa.check_prior(run, jobs, REPO, self.matrix, changed)
        base, retry = qa.check_prior(run, jobs, REPO, self.matrix, changed, True)
        self.assertEqual(base, qa.KEYPAD_BASE)
        self.assertEqual({(row["flavor"], row["group"]) for row in retry}, failures)
        wrong = dict(run, head_sha=SHA)
        with self.assertRaises(ValueError):
            qa.check_prior(wrong, jobs, REPO, self.matrix, changed, True)
        with self.assertRaises(ValueError):
            qa.check_prior(run, jobs, REPO, self.matrix, changed + ["app/build.gradle.kts"], True)
        partial, partial_jobs = self.prior(failures - {("kosher", "keys-main")})
        partial["head_sha"] = qa.KEYPAD_BASE
        with self.assertRaises(ValueError):
            qa.check_prior(partial, partial_jobs, REPO, self.matrix, changed, True)

    def test_second_retest_inherits_only_exact_eight_keypad_successes(self):
        original_retry = [row for row in self.matrix if row["group"] in qa.KEYPAD_GROUPS]
        run = {"id": int(qa.FIRST_RETEST_RUN), "head_sha": qa.FIRST_RETEST_SHA,
               "status": "completed", "conclusion": "failure", "event": "workflow_dispatch",
               "path": qa.WORKFLOW, "run_attempt": 1, "head_repository": {"full_name": REPO}}
        jobs = [
            {"name": "Plan mandatory Android 11 groups", "conclusion": "success"},
            {"name": "Verified original D-Mail APKs and failed groups passed", "conclusion": "failure"},
            {"name": "All mandatory D-Mail groups passed", "conclusion": "skipped"},
            {"name": "Build / ${{ matrix.edition }}", "conclusion": "skipped"},
        ] + [{"name": qa.job_name(row), "conclusion": "failure" if row["group"] == "outbox-search"
              else "success"} for row in original_retry]
        response = {"total_count": len(jobs), "jobs": jobs}
        retry = qa.check_first_retest(run, response, REPO, original_retry, qa.KEYPAD_DIFF, True)
        self.assertEqual({(row["flavor"], row["group"]) for row in retry},
                         {(flavor, "outbox-search") for flavor in qa.EDITION})
        for wrong_run, wrong_response, changed, verified in [
            (dict(run, head_sha=SHA), response, qa.KEYPAD_DIFF, True),
            (run, response, qa.KEYPAD_DIFF, False),
            (run, response, qa.KEYPAD_DIFF | {"app/build.gradle.kts"}, True),
            (run, {"total_count": len(jobs), "jobs": jobs[:-1]}, qa.KEYPAD_DIFF, True),
        ]:
            with self.assertRaises(ValueError):
                qa.check_first_retest(wrong_run, wrong_response, REPO, original_retry, changed, verified)
        for group in ("keys-main", "outbox-search"):
            wrong = copy.deepcopy(response)
            next(job for job in wrong["jobs"] if job["name"].endswith("/ " + group))["conclusion"] = "skipped"
            with self.assertRaises(ValueError):
                qa.check_first_retest(run, wrong, REPO, original_retry, qa.KEYPAD_DIFF, True)

    def test_isolated_results_must_prove_each_exact_class(self):
        group = "outbox-search"
        classes = self.groups[group]["selector"].split(",")
        self.assertEqual(len(classes), 2)
        for cls in classes:
            cases = [case for case in self.groups[group]["cases"] if case.startswith(cls + "#")]
            result = ""
            for case in cases:
                name, method = case.split("#")
                result += f"INSTRUMENTATION_STATUS: class={name}\nINSTRUMENTATION_STATUS: test={method}\nINSTRUMENTATION_STATUS_CODE: 0\n"
            result += f"OK ({len(cases)} tests)\n"
            qa.verify_result(group, result, self.groups, cls)
            with self.assertRaises(ValueError):
                qa.verify_result(group, result, self.groups, next(other for other in classes if other != cls))
            with self.assertRaises(ValueError):
                qa.verify_result(group, result, self.groups)

    def test_prior_rejects_partial_skipped_bad_build_or_wrong_repository(self):
        run, jobs = self.prior({("plus", "reader-nav")})
        variants = []
        missing = copy.deepcopy(jobs)
        missing["jobs"].pop()
        missing["total_count"] -= 1
        variants.append((run, missing))
        truncated = copy.deepcopy(jobs)
        truncated["total_count"] += 1
        variants.append((run, truncated))
        skipped = copy.deepcopy(jobs)
        next(j for j in skipped["jobs"] if j["name"].startswith("Android 11 / "))["conclusion"] = "skipped"
        variants.append((run, skipped))
        bad_build = copy.deepcopy(jobs)
        next(j for j in bad_build["jobs"] if j["name"] == "Build / Kosher")["conclusion"] = "failure"
        variants.append((run, bad_build))
        variants.append((dict(run, head_repository={"full_name": "outside/D-Mail"}), jobs))
        variants.append((dict(run, run_attempt=2), jobs))
        variants.append((dict(run, conclusion="success"), jobs))
        for wrong_run, wrong_jobs in variants:
            with self.assertRaises(ValueError):
                qa.check_prior(wrong_run, wrong_jobs, REPO, self.matrix, [])

    def test_changing_setup_harness_requires_no_inherited_setup_success(self):
        change = ["tools/ci/android_smoke.py"]
        run, jobs = self.prior({("plus", "setup")})
        with self.assertRaises(ValueError):
            qa.check_prior(run, jobs, REPO, self.matrix, change)
        failures = {(flavor, "setup") for flavor in qa.EDITION}
        run, jobs = self.prior(failures)
        _, retry = qa.check_prior(run, jobs, REPO, self.matrix, change)
        self.assertEqual({(row["flavor"], row["group"]) for row in retry}, failures)

    def test_artifact_source_flavor_and_exact_apk_digests(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            outputs = root / "app/build/outputs/apk"
            app = outputs / "kosher/debug/a.apk"
            test = outputs / "androidTest/kosher/debug/t.apk"
            app.parent.mkdir(parents=True)
            test.parent.mkdir(parents=True)
            app.write_bytes(b"synthetic app bytes")
            test.write_bytes(b"synthetic test bytes")
            artifact = root / "artifact"
            qa.package("kosher", SHA, artifact, root)
            qa.verify("kosher", SHA, artifact)
            with self.assertRaises(ValueError):
                qa.verify("plus", SHA, artifact)
            with self.assertRaises(ValueError):
                qa.verify("kosher", "b" * 40, artifact)
            original = (artifact / "app.apk").read_bytes()
            (artifact / "app.apk").write_bytes(b"changed APK")
            with self.assertRaises(ValueError):
                qa.verify("kosher", SHA, artifact)
            (artifact / "app.apk").write_bytes(original)
            (artifact / "unknown").write_text("unexpected")
            with self.assertRaises(ValueError):
                qa.verify("kosher", SHA, artifact)
            (artifact / "unknown").unlink()
            qa.verify("kosher", SHA, artifact)

    def result(self, cases, statuses=None, count=None):
        statuses = statuses or {}
        rows = []
        for case in cases:
            cls, method = case.split("#")
            rows += [f"INSTRUMENTATION_STATUS: class={cls}", f"INSTRUMENTATION_STATUS: test={method}",
                     "INSTRUMENTATION_STATUS_CODE: 1", f"INSTRUMENTATION_STATUS: class={cls}",
                     f"INSTRUMENTATION_STATUS: test={method}",
                     f"INSTRUMENTATION_STATUS_CODE: {statuses.get(case, 0)}"]
        n = len(cases) if count is None else count
        rows += ["INSTRUMENTATION_RESULT: stream=", f"OK ({n} tests)" if n != 1 else "OK (1 test)",
                 "INSTRUMENTATION_CODE: -1"]
        return "\n".join(rows)

    def test_instrumentation_result_requires_exact_terminal_identities(self):
        group = "reader-nav"
        cases = self.groups[group]["cases"]
        qa.verify_result(group, self.result(cases), self.groups)
        qa.verify_result(group, self.result(cases, {cases[0]: -4}), self.groups)
        for bad in (self.result([], count=0), self.result(cases[:-1], count=len(cases)),
                    self.result(cases + [cases[0]], count=len(cases)),
                    self.result(cases, {cases[0]: -2}),
                    self.result(["wrong.Class#test"] + cases[1:]),
                    f"OK ({len(cases)} tests)"):
            with self.assertRaises(ValueError):
                qa.verify_result(group, bad, self.groups)

    def test_workflow_keeps_parallel_builds_guarded_groups_and_aggregates(self):
        workflow = (qa.ROOT / qa.WORKFLOW).read_text()
        shell = (qa.ROOT / "tools/ci/android-e2e.sh").read_text()
        self.assertIn('max-parallel: 4', workflow)
        self.assertIn('matrix: ${{ fromJSON(needs.plan.outputs.matrix) }}', workflow)
        self.assertIn(':app:test${EDITION}DebugUnitTest', workflow)
        self.assertIn('qa-groups.py verify "$FLAVOR" "$APK_COMMIT"', workflow)
        self.assertIn('All mandatory D-Mail groups passed', workflow)
        self.assertIn('Verified original D-Mail APKs and failed groups passed', workflow)
        self.assertIn('android_smoke.py "$package"', shell)
        self.assertIn('am instrument -w -r', shell)
        self.assertIn('qa-groups.py verify-result', shell)
        self.assertIn('wm size 240x320', shell)


if __name__ == "__main__":
    unittest.main()
