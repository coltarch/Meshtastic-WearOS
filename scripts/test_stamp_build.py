#!/usr/bin/env python3
"""Exercise the phone and Wear identity stamps together through the real shell entry point."""

import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name("stamp-build.sh")


class StampBuildTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / "android-app.module-template.yaml").write_text("settings:\n  android:\n    versionCode: 1\n")
        for flavor in ("foss", "google"):
            path = self.root / "apps" / f"android-{flavor}" / "module.yaml"
            path.parent.mkdir(parents=True)
            path.write_text(
                "settings:\n  android:\n"
                f"    applicationId: com.geeksville.mesh.{flavor}.debug\n"
                f"    versionName: 1.0.0 (1) {flavor}\n"
                "plugins:\n  android-build-config:\n"
                f"    applicationId: com.geeksville.mesh.{flavor}.debug\n"
                "    versionCode: 1\n"
                f"    versionName: 1.0.0 (1) {flavor}\n"
            )
        wear = self.root / "wear" / "module.yaml"
        wear.parent.mkdir()
        wear.write_text(
            "dependencies:\n  - //core/takserver\nsettings:\n  android:\n"
            "    applicationId: com.geeksville.mesh.foss.debug\n"
            "    versionCode: 1\n    versionName: 1.0.0 (1) foss\n"
        )

    def stamp(self, channel):
        env = dict(os.environ, STAMP_ROOT=str(self.root), MAPS_API_KEY="")
        subprocess.run(["bash", str(SCRIPT), "2.8.7", "42", channel], env=env, check=True, capture_output=True, text=True)

    def assert_ids(self, channel):
        for flavor in ("foss", "google"):
            text = (self.root / "apps" / f"android-{flavor}" / "module.yaml").read_text()
            expected = "com.geeksville.mesh" if channel == "release" else f"com.geeksville.mesh.{flavor}.debug"
            self.assertEqual([expected, expected], re.findall(r"(?m)^\s+applicationId: (\S+)$", text))
            self.assertEqual([f"2.8.7 (42) {flavor}"] * 2, re.findall(r"(?m)^    versionName: (.+)$", text))
        wear = (self.root / "wear" / "module.yaml").read_text()
        expected = "com.geeksville.mesh" if channel == "release" else "com.geeksville.mesh.foss.debug"
        self.assertIn(f"    applicationId: {expected}\n", wear)
        self.assertIn("    versionCode: 42\n", wear)
        self.assertIn("    versionName: 2.8.7 (42) foss\n", wear)
        self.assertIn("  - //core/takserver\n", wear)

    def test_release_then_debug_and_snapshot_restamps_all_ids(self):
        for channel in ("release", "dev", "snapshot"):
            with self.subTest(channel=channel):
                self.stamp(channel)
                self.assert_ids(channel)


if __name__ == "__main__":
    unittest.main()
