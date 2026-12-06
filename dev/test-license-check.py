"""Negative fixtures for the packaged license check."""
import json
from pathlib import Path
import runpy
import unittest

check = runpy.run_path(str(Path(__file__).with_name("check-licenses.py")))


class LicenseCheckTest(unittest.TestCase):
    def setUp(self):
        self.app = dict(id="app", version="1", license="MIT", text="Full MIT text")
        self.lib = dict(id="library", version="2", license="Apache-2.0", text="Full Apache text")
        self.expected = {"app": "1", "library": "2"}

    def validate(self, *entries):
        # Both copies have the same defect, so the byte comparison alone succeeds.
        data = json.dumps(entries).encode()
        return check["validate"](self.expected, data, data)

    def test_valid(self):
        self.assertEqual(self.validate(self.app, self.lib), 2)

    def test_missing_component(self):
        with self.assertRaisesRegex(ValueError, "missing components.*library"):
            self.validate(self.app)

    def test_wrong_version(self):
        with self.assertRaisesRegex(ValueError, "missing components.*library"):
            self.validate(self.app, dict(self.lib, version="1"))

    def test_prohibited_license(self):
        with self.assertRaisesRegex(ValueError, "prohibited license"):
            self.validate(self.app, dict(self.lib, license="Apache-2.0 / GPL-3.0-only"))

    def test_missing_go_memmove_notice(self):
        data = json.dumps([dict(self.lib, id="go", license="BSD-3-Clause / MIT")]).encode()
        with self.assertRaisesRegex(ValueError, "amd64 memmove MIT notice"):
            check["check_toolchain_notice"](data)


if __name__ == "__main__":
    unittest.main()
