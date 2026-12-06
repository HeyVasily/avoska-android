"""Negative fixtures for the packaged license check."""
import json
from pathlib import Path
import runpy
import unittest
from zipfile import ZipFile

from license_inventory import DATA, PSL_ID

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



class BundledNoticeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with ZipFile("app/build/outputs/apk/debug/app-debug.apk") as apk:
            items = json.loads(apk.read("assets/open-source-licenses.json"))
        cls.entries = {item["id"]: item for item in items}
        cls.reviewed = json.loads((DATA / "reviewed-notices.json").read_text())

    def validate_same_bytes(self, item):
        data = json.dumps([item]).encode()
        return check["validate"]({item["id"]: item["version"]}, data, data, self.reviewed)

    def test_linked_module_and_generator_notices(self):
        for component, credit, license_id in (
            ("github.com/prometheus/client_golang", "Copyright (c) 2015 Björn Rabenstein", "MIT"),
            ("google.golang.org/protobuf", "Copyright 2008 Google Inc.  All rights reserved.", "BSD-3-Clause"),
            ("go", "Author: Marc Bevand", "Public Domain"),
        ):
            with self.subTest(component=component):
                entry = self.entries[component]
                self.assertIn(credit, entry["text"])
                self.assertIn(license_id, entry["license"].split(" / "))

    def test_removed_go_mit_retention_clause(self):
        entry = self.entries["go"]
        clause = ("The above copyright notice and this permission notice shall be included in\n"
                  "all copies or substantial portions of the Software.")
        self.assertIn(clause, entry["text"])
        self.assertEqual(self.validate_same_bytes(entry), 1)
        damaged = dict(entry, text=entry["text"].replace(clause, ""))
        with self.assertRaisesRegex(ValueError, "go: notice text differs"):
            self.validate_same_bytes(damaged)

    def test_replaced_psl_notice_and_license(self):
        entry = self.entries[PSL_ID]
        self.assertEqual(self.validate_same_bytes(entry), 1)
        with self.assertRaisesRegex(ValueError, "license differs from the reviewed record"):
            self.validate_same_bytes(dict(entry, license="Apache-2.0", text="Copyright Square"))
        with self.assertRaisesRegex(ValueError, "notice text differs from the reviewed record"):
            self.validate_same_bytes(dict(entry, text="Copyright Square"))


if __name__ == "__main__":
    unittest.main()
