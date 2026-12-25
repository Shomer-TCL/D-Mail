#!/usr/bin/env python3
"""Host-only synthetic ZIPs, fake APK tools and mock draft API. Never contacts GitHub."""
import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("release_apk", HERE / "release-apk.py")
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)

AAPT = '''#!/usr/bin/env python3
import json,sys,zipfile
with zipfile.ZipFile(sys.argv[-1]) as z:
    p=json.loads(z.read("fixture.json"))
print("package: name='%s' versionCode='%s' versionName='%s'" % (p['package'],p['code'],p['version']))
'''
API = '''#!/usr/bin/env python3
import hashlib,json,os,sys,urllib.parse
from pathlib import Path
state=Path(os.environ["FIXTURE_STATE"])
data=json.loads(state.read_text())
args=sys.argv[1:]
if Path(sys.argv[0]).name=="gh":
    print(json.dumps([[data["release"]] if data["release"] else []]))
    sys.exit(0)
url=next(x for x in args if x.startswith("https://"))
if "uploads.github.com" in url:
    p=Path(args[args.index("--data-binary")+1][1:])
    name=urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["name"][0]
    info={"id":100+len(data["release"]["assets"]),"name":name,"size":p.stat().st_size,
          "digest":"sha256:"+hashlib.sha256(p.read_bytes()).hexdigest()}
    data["release"]["assets"].append(info)
    data["uploads"]+=1
    result=info
elif "-X" in args and args[args.index("-X")+1]=="POST":
    data["creates"]+=1
    result=json.loads(args[args.index("-d")+1])
    result.update(id=123,assets=[])
    data["release"]=result
else:
    result=data["release"]
state.write_text(json.dumps(data))
print(json.dumps(result))
'''


class ReleaseFixtureTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.old = Path.cwd()
        os.chdir(self.root)
        self.addCleanup(os.chdir, self.old)
        self.env = patch.dict(os.environ, {"GITHUB_SHA": "a" * 40, "GITHUB_RUN_ID": "1234"})
        self.env.start()
        self.addCleanup(self.env.stop)
        self.gradle = self.root / "build.gradle.kts"
        self.gradle.write_text('versionCode = 6\nversionName = "0.1.5"\n')
        self.tools = self.root / "bin"
        self.tools.mkdir()
        self.aapt = self.tools / "aapt"
        self.aapt.write_text(AAPT)
        self.aapt.chmod(0o755)
        self.sign = self.tools / "apksigner"
        self.sign.write_text("#!/bin/sh\nexit 1\n")
        self.sign.chmod(0o755)
        self.artifacts = self.root / "release-apks"
        self.artifacts.mkdir()
        for flavor, pkg in release.FLAVORS.items():
            raw = Path("app/build/outputs/apk") / flavor / "release" / release.apk_name(flavor)
            raw.parent.mkdir(parents=True)
            self.apk(raw, pkg)
            release.stage(flavor, self.gradle, self.aapt, self.sign, self.artifacts / f"dmail-unsigned-{flavor}")

    def apk(self, path, pkg, ver="0.1.5", signed=False):
        with zipfile.ZipFile(path, "w") as z:
            z.writestr("fixture.json", json.dumps(dict(package=pkg, code="6", version=ver)))
            z.writestr("AndroidManifest.xml", "synthetic; fake aapt only")
            if signed:
                z.writestr("META-INF/TEST.SF", "synthetic signature marker")

    def validate(self):
        release.validate(self.gradle, self.aapt, self.sign, self.artifacts)

    def test_four_current_run_apks_and_fail_closed_on_scope_or_byte_mismatch(self):
        self.validate()
        manifest = self.artifacts / "dmail-unsigned-kosher" / "manifest.json"
        original = manifest.read_text()
        for key, value in (("head_sha", "b"*40), ("run_id", "1000"), ("sha256", "bad"), ("versionCode", "7")):
            modified = json.loads(original)
            modified[key] = value
            manifest.write_text(json.dumps(modified))
            with self.assertRaises(ValueError):
                self.validate()
        manifest.write_text(original)
        extra = self.artifacts / "unrelated"
        extra.mkdir()
        with self.assertRaises(ValueError):
            self.validate()
        extra.rmdir()
        self.validate()

    def test_wrong_package_wrong_version_signed_or_tampered_apk_rejected(self):
        path = self.artifacts / "dmail-unsigned-plus" / release.apk_name("plus")
        for pkg, ver, signed in (("com.shomer.email", "0.1.5", False),
                                 ("com.shomer.email.plus", "0.1.4", False),
                                 ("com.shomer.email.plus", "0.1.5", True)):
            self.apk(path, pkg, ver, signed)
            with self.assertRaises(ValueError):
                self.validate()
        self.apk(path, "com.shomer.email.plus")
        with zipfile.ZipFile(path, "a") as z:
            z.writestr("tampered.txt", "changed")
        with self.assertRaises(ValueError):
            self.validate()

    def test_single_draft_idempotent_resume_and_foreign_draft_is_not_modified(self):
        self.validate()
        state = self.root / "state.json"
        state.write_text(json.dumps(dict(release=None, creates=0, uploads=0)))
        for tool in ("gh", "curl"):
            f = self.tools / tool
            f.write_text(API)
            f.chmod(0o755)
        env = os.environ | {"PATH": str(self.tools)+":"+os.environ["PATH"], "FIXTURE_STATE": str(state),
                            "GITHUB_REPOSITORY": "fixture/D-Mail", "GH_TOKEN": "fixture-not-a-secret",
                            "TAG": "v0.1.5", "TITLE": "0.1.5"}
        def invoke():
            return subprocess.run(["bash", str(HERE / "create-unsigned-draft.sh"), str(self.artifacts)],
                                  env=env, capture_output=True, text=True)
        for expected_uploads in (4, 4):
            result = invoke()
            self.assertEqual(0, result.returncode, result.stdout+result.stderr)
            current = json.loads(state.read_text())
            self.assertEqual(1, current["creates"])
            self.assertEqual(expected_uploads, current["uploads"])
        # Resume a partially uploaded same-run draft, e.g. after an API interruption.
        current["release"]["assets"].pop()
        state.write_text(json.dumps(current))
        result = invoke()
        self.assertEqual(0, result.returncode, result.stdout+result.stderr)
        current = json.loads(state.read_text())
        self.assertEqual((1, 5), (current["creates"], current["uploads"]))
        current["release"]["body"] = "foreign draft"
        state.write_text(json.dumps(current))
        result = invoke()
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(current, json.loads(state.read_text()))


if __name__ == "__main__":
    unittest.main()
