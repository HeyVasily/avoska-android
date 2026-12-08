"""Exercise the VLC downloader against a local F-Droid response fixture."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from zipfile import ZipFile

from dev.e2e.device import DEV


class FetchVlcTest(unittest.TestCase):
    def setUp(self):
        fixture = tempfile.TemporaryDirectory()
        self.addCleanup(fixture.cleanup)
        self.root = Path(fixture.name)
        curl = self.root / "curl"
        curl.write_text("""#!/usr/bin/env python3
from pathlib import Path
import os, shutil, sys

root = Path(os.environ["VLC_FIXTURE"])
name = sys.argv[-1].rsplit("/", 1)[-1]
source = root / ("index.json" if name == "org.videolan.vlc" else name)
with (root / "requests").open("a") as out:
    print(name, file=out)
if not source.exists():
    sys.exit(22)
shutil.copyfile(source, sys.argv[sys.argv.index("-o") + 1])
""")
        curl.chmod(0o700)
        (self.root / "index.json").write_text(json.dumps({
            "suggestedVersionCode": 101,
            "packages": [{"versionCode": code, "versionName": str(code)} for code in (101, 102, 103)],
        }))
        self.apk(102, "x86_64")
        self.output = self.root / "vlc.apk"

    def apk(self, code, abi):
        with ZipFile(self.root / f"org.videolan.vlc_{code}.apk", "w") as archive:
            archive.writestr("AndroidManifest.xml", b"fixture")
            archive.writestr(f"lib/{abi}/libvlc.so", b"fixture")

    def fetch(self):
        return subprocess.run(
            ["bash", DEV / "fetch-vlc.sh", self.output],
            env={**os.environ, "PATH": f"{self.root}:{os.environ['PATH']}", "VLC_FIXTURE": str(self.root)},
            capture_output=True, timeout=10,
        )

    def test_only_verified_incompatibility_allows_an_older_code(self):
        self.apk(103, "arm64-v8a")
        result = self.fetch()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.output.read_bytes(), (self.root / "org.videolan.vlc_102.apk").read_bytes())

    def test_newest_download_failure_aborts_before_considering_older_apk(self):
        self.assert_aborts()

    def test_corrupt_newest_download_aborts_before_considering_older_apk(self):
        (self.root / "org.videolan.vlc_103.apk").write_bytes(b"partial zip")
        self.assert_aborts()

    def assert_aborts(self):
        self.assertNotEqual(self.fetch().returncode, 0)
        self.assertFalse(self.output.exists())
        self.assertEqual((self.root / "requests").read_text().splitlines(),
                         ["org.videolan.vlc", "org.videolan.vlc_103.apk"])
