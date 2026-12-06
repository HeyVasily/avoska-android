"""Check that the debug APK and release App Bundle carry their generated inventory."""
import json
from pathlib import Path
from zipfile import ZipFile

NAME = "open-source-licenses.json"
BUILD = Path("app/build")
for variant, archive, prefix in (
    ("debug", BUILD / "outputs/apk/debug/app-debug.apk", ""),
    ("release", BUILD / "outputs/bundle/release/app-release.aab", "base/"),
):
    try:
        expected = (BUILD / "generated/open-source-licenses" / variant / NAME).read_bytes()
        with ZipFile(archive) as package:
            actual = package.read(f"{prefix}assets/{NAME}")
        if expected != actual:
            raise ValueError(f"{NAME} differs from the generated inventory")
        print(f"licenses: {archive.name} carries {len(json.loads(actual))} components")
    except (OSError, KeyError, ValueError) as error:
        raise SystemExit(f"licenses: {archive}: {error}") from error
