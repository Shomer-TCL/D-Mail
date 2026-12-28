#!/usr/bin/env python3
import importlib.util
from pathlib import Path
import tempfile
import unittest
import warnings
import zipfile

spec = importlib.util.spec_from_file_location("rebuild", Path(__file__).with_name("search-rebuild.py"))
rebuild = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rebuild)


class SearchRebuildTest(unittest.TestCase):
    def write(self, path, extra=(), dex=b"original dex", signature=b"old"):
        with zipfile.ZipFile(path, "w") as z:
            for name, data in [("classes.dex", dex), ("AndroidManifest.xml", b"manifest"),
                               ("resources.arsc", b"resources"), ("META-INF/keep.txt", b"real metadata"),
                               ("META-INF/MANIFEST.MF", signature), ("META-INF/DEBUG.SF", signature),
                               ("META-INF/DEBUG.RSA", signature), *extra]:
                z.writestr(name, data)

    def test_only_signature_records_and_zip_metadata_may_differ(self):
        with tempfile.TemporaryDirectory() as tmp:
            old, new, proof = [Path(tmp) / name for name in ("old.apk", "new.apk", "proof.json")]
            self.write(old)
            self.write(new, signature=b"new")
            rebuild.compare(old, new, proof)
            self.assertIn("META-INF/keep.txt", proof.read_text())
            self.assertNotIn("DEBUG.RSA", proof.read_text())
            self.write(new, dex=b"different runtime")
            with self.assertRaises(ValueError):
                rebuild.compare(old, new, proof)
            self.write(new, extra=[("META-INF/unrelated.SF", b"not a signer")])
            with self.assertRaises(ValueError):
                rebuild.compare(old, new, proof)

    def test_duplicate_zip_paths_fail_even_if_contents_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "bad.apk"
            with warnings.catch_warnings():
                warnings.simplefilter("ignore")
                self.write(apk, extra=[("classes.dex", b"original dex")])
            with self.assertRaises(ValueError):
                rebuild.payload(apk)

    def test_second_run_requires_exact_four_failed_groups(self):
        qa = rebuild.qa
        retry = [{"flavor": flavor, "edition": edition, "group": "outbox-search"}
                 for flavor, edition in qa.EDITION.items()]
        run = {"id": int(rebuild.SECOND_RUN), "head_sha": rebuild.SECOND_SHA, "status": "completed",
               "conclusion": "failure", "event": "workflow_dispatch", "path": qa.WORKFLOW,
               "run_attempt": 1, "head_repository": {"full_name": "Shomer-TCL/D-Mail"}}
        jobs = [{"name": qa.job_name(row), "conclusion": "failure"} for row in retry] + [
            {"name": "Plan mandatory Android 11 groups", "conclusion": "success"},
            {"name": "Verified original D-Mail APKs and failed groups passed", "conclusion": "failure"},
            {"name": "All mandatory D-Mail groups passed", "conclusion": "skipped"},
            {"name": "Build / ${{ matrix.edition }}", "conclusion": "skipped"}]
        response = {"total_count": len(jobs), "jobs": jobs}
        rebuild.check_second(run, response, "Shomer-TCL/D-Mail", retry)
        jobs[0]["conclusion"] = "success"
        with self.assertRaises(ValueError):
            rebuild.check_second(run, response, "Shomer-TCL/D-Mail", retry)


if __name__ == "__main__":
    unittest.main()
