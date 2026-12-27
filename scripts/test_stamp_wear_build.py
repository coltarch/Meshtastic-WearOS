#!/usr/bin/env python3
"""Checks for the Wear build identity stamp."""

import importlib.util
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name("stamp-wear-build.py")
spec = importlib.util.spec_from_file_location("stamp_wear", SCRIPT)
stamp_wear = importlib.util.module_from_spec(spec)
spec.loader.exec_module(stamp_wear)


class WearStampTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.module = Path(self.tmp.name) / "module.yaml"
        self.original = (
            "dependencies:\n  - //core/takserver\nsettings:\n  android:\n"
            "    applicationId: com.geeksville.mesh.foss.debug\n"
            "    versionCode: 1\n    versionName: 1.0.0 (1) foss\n"
        )
        self.module.write_text(self.original, encoding="utf-8")

    def test_id_matches_phone_for_each_channel_and_flavor(self):
        for channel in ("dev", "snapshot", "release"):
            for flavor in ("foss", "google"):
                with self.subTest(channel=channel, flavor=flavor):
                    self.module.write_text(self.original, encoding="utf-8")
                    stamp_wear.stamp(self.module, "2.8.7", "42", flavor, channel)
                    result = self.module.read_text(encoding="utf-8")
                    app_id = "com.geeksville.mesh" if channel == "release" else f"com.geeksville.mesh.{flavor}.debug"
                    self.assertIn(f"    applicationId: {app_id}\n", result)
                    self.assertIn("    versionCode: 42\n", result)
                    self.assertIn(f"    versionName: 2.8.7 (42) {flavor}\n", result)
                    self.assertIn("  - //core/takserver\n", result)

    def test_missing_or_duplicate_key_does_not_write_a_partial_stamp(self):
        broken = self.original.replace("    versionCode: 1\n", "")
        self.module.write_text(broken, encoding="utf-8")
        with self.assertRaises(ValueError):
            stamp_wear.stamp(self.module, "2.8.7", "42", "google", "dev")
        self.assertEqual(broken, self.module.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
