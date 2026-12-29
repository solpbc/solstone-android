# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (c) 2026 sol pbc

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "pull-released-apk.sh"
APK = b"published bytes"
DIGEST = "sha256:" + hashlib.sha256(APK).hexdigest()


class PullReleasedApkTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.dest = self.root / "staged.apk"
        self.log = self.root / "calls"
        self.gh = self.root / "gh"
        shutil.copyfile(Path(__file__).with_name("fake_gh.py"), self.gh)
        self.gh.chmod(0o755)
        (self.root / "phone-real-release.apk").write_bytes(APK)

    def pull(self, version, tag, names, surface="phone", override="", digest=DIGEST):
        assets = [{"name": name, "digest": digest} for name in names]
        (self.root / "release.json").write_text(json.dumps({"tagName": tag, "assets": assets}))
        self.log.write_text("")
        env = dict(os.environ, GH_BIN=str(self.gh), GH_LOG=str(self.log), GH_STATE=str(self.root),
                   GH_APK="", SURFACE=surface, ASSET_NAME=override)
        return subprocess.run([SCRIPT, version, self.dest], env=env, capture_output=True, text=True)

    def test_published_names(self):
        for version, tag, name, surface, override in (
            ("2.1.0", "v2.1.0", "phone-real-release.apk", "phone", ""),
            ("2.1.1", "v2.1.1", "phone-real-release.apk", "phone", ""),
            ("2.1.2", "v2.1.2", "solstone-android-2.1.2.apk", "phone", ""),
            ("2.1.85", "v2.1.85", "solstone-android-2.1.85.apk", "phone", ""),
            ("2.1.85", "v2.1.85", "custom.apk", "phone", "custom.apk"),
            ("1.0.10", "wear-v1.0.10", "solstone-wear-1.0.10.apk", "wear", "ignored.apk"),
        ):
            with self.subTest(tag=tag, name=name):
                result = self.pull(version, tag, ["other.apk", name], surface, override)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(self.dest.read_bytes(), APK)
                self.dest.unlink()
                view, download = self.log.read_text().splitlines()
                self.assertIn(f"release view {tag} ", view)
                self.assertIn(f"release download {tag} ", download)
                self.assertIn(f"--pattern {name} ", download)

    def test_refusals_do_not_stage_or_replace_bytes(self):
        name = "solstone-android-2.1.85.apk"
        for names, digest, reason in (
            ([], DIGEST, "release-unreadable"),
            (["phone-real-release.apk"], DIGEST, "release-unreadable"),
            ([name, name], DIGEST, "release-unreadable"),
            ([name], "", "release-unreadable"),
            ([name], "sha256:" + "a" * 64, "digest-mismatch"),
        ):
            with self.subTest(names=names, reason=reason):
                self.dest.unlink(missing_ok=True)
                result = self.pull("2.1.85", "v2.1.85", names, digest=digest)
                self.assertEqual(result.returncode, 1)
                self.assertIn(reason, result.stderr)
                self.assertFalse(self.dest.exists())
        self.dest.write_bytes(b"keep")
        result = self.pull("2.1.85", "v2.1.85", [name])
        self.assertEqual(result.returncode, 1)
        self.assertIn("destination-occupied", result.stderr)
        self.assertEqual(self.dest.read_bytes(), b"keep")
