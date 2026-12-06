"""Generate the license asset from the bridge and one Android runtime classpath."""
import argparse
from hashlib import sha256
from io import BytesIO
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "dev/licenses"
ALLOWED = {"Apache-2.0", "BSD-2-Clause", "BSD-3-Clause", "ISC", "MIT", "MPL-2.0", "Public Domain"}
SYNCTHING = "github.com/syncthing/syncthing"
ENGINE = "github.com/HeyVasily/avoska-android/engine"
LEGAL_FILE = re.compile(r"(license|notice|copying|copyright|patents)([._-].*)?", re.I)


def entry(component, version, licenses, texts, name=None, source=None):
    if not version or not licenses or set(licenses) - ALLOWED or not any(t.strip() for t in texts):
        raise ValueError(f"{component}@{version}: missing or prohibited license ({licenses})")
    result = dict(id=component, name=name or component, version=version,
                  license=" / ".join(licenses), text="\n\n".join(dict.fromkeys(t.strip() for t in texts)))
    if source:
        result["source"] = source
    return result


def go_licenses(bridge):
    reviewed = json.loads((DATA / "go.json").read_text())
    version = re.search(r"^go (\S+)$", (ROOT / "engine/go.mod").read_text(), re.M)[1]
    toolchain = f"go{version}"

    def go(*args):
        return subprocess.check_output(
            ("go", *args), cwd=ROOT / "engine", env={**os.environ, "GOTOOLCHAIN": toolchain}, text=True,
        )

    cache = Path(go("env", "GOMODCACHE").strip())
    goroot = Path(go("env", "GOROOT").strip())

    def license_parts(component, directory, extra=()):
        paths = sorted(p for p in directory.iterdir() if p.is_file() and LEGAL_FILE.fullmatch(p.name))
        if not any(path.name.lower().startswith(("license", "copying")) for path in paths):
            raise ValueError(f"{component}: no license file in {directory}")
        paths.extend(directory / p for p in extra)
        texts, licenses = [], []
        for path in paths:
            raw = path.read_bytes()
            if path.name.lower().startswith(("license", "copying")):
                digest = sha256(raw).hexdigest()
                if digest not in reviewed:
                    raise ValueError(f"{component}: review {path.name} (SHA-256 {digest})")
                licenses.extend(reviewed[digest])
            texts.append(raw.decode("utf-8"))
        if "Apache-2.0" in licenses and not any("TERMS AND CONDITIONS FOR USE" in t for t in texts):
            texts.append((DATA / "Apache-2.0.txt").read_text())
        return sorted(set(licenses)), texts

    modules = {}
    with ZipFile(bridge) as aar, TemporaryDirectory() as tmp:
        libraries = sorted(n for n in aar.namelist() if re.fullmatch(r"jni/[^/]+/libgojni\.so", n))
        if not libraries:
            raise ValueError("Bridge AAR contains no Go libraries")
        for library in libraries:
            binary = Path(tmp) / "libgojni.so"
            binary.write_bytes(aar.read(library))
            info = json.loads(go("version", "-m", "-json", str(binary)))
            if info["GoVersion"] != toolchain:
                raise ValueError(f"{library}: expected Go {version}, found {info['GoVersion']}")
            for dep in info["Deps"]:
                if dep["Path"] != ENGINE:
                    module = dep.get("Replace") or dep
                    modules[module["Path"], module["Version"]] = module

    yield entry("go", version, *license_parts("Go", goroot), name="Go standard library")
    if not any(path == SYNCTHING for path, _ in modules):
        raise ValueError("Bridge build metadata is missing Syncthing")
    for path, version in sorted(modules):
        escaped = re.sub(r"[A-Z]", lambda match: "!" + match[0].lower(), path)
        directory = cache / f"{escaped}@{version}"
        if not modules[path, version].get("Sum"):
            raise ValueError(f"{path}@{version}: expected a checksummed Go module")
        extra = {
            "github.com/hashicorp/golang-lru/v2": ("simplelru/LICENSE_list",),
            "github.com/prometheus/client_golang": ("internal/github.com/golang/gddo/LICENSE",),
        }.get(path, ())
        licenses, texts = license_parts(path, directory, extra)
        name, source = None, None
        if path in {SYNCTHING, "github.com/hashicorp/golang-lru/v2"}:
            # GitHub understands tags and commit IDs. Go pseudo-versions encode the commit ID.
            ref = version.rsplit("-", 1)[-1] if re.search(r"[.-]\d{14}-[a-f0-9]{12}$", version) else version
            source = f"https://{path.removesuffix('/v2')}/tree/{ref}"
        if path == SYNCTHING:
            name = "Syncthing"
            notice = (directory / "lib/syncthing/syncthing.go").read_text().splitlines()[0]
            texts.insert(0, notice.removeprefix("// "))
        yield entry(path, version, licenses, texts, name, source)

        if path == "github.com/mattn/go-sqlite3":
            header = (directory / "sqlite3-binding.h").read_text()
            sqlite_version = re.search(r'^#define SQLITE_VERSION\s+"([^"]+)"', header, re.M)[1]
            notice = re.search(r"(?s)/\*\n(.*?)\n\*{5,}", header)[1]
            if "disclaims copyright" not in notice:
                raise ValueError("Review the SQLite amalgamation copyright notice")
            yield entry("sqlite", sqlite_version, ["Public Domain"],
                        ["\n".join(line.removeprefix("**").strip() for line in notice.splitlines())],
                        name="SQLite")


def ndk_license():
    script = (ROOT / "dev/build-bridge.sh").read_text()
    version = re.search(r"^NDK_VERSION=(\S+)$", script, re.M)[1]
    # The Android linker adds the Bionic startup objects to both bridge libraries.
    notice = (DATA / f"bionic-crt-{version}.txt").read_text()
    return entry("android-bionic-crt", version, ["BSD-2-Clause"], [notice],
                 name="Android NDK startup code")


def archive_notices(archive):
    for name in sorted(archive.namelist()):
        if not name.endswith("/") and LEGAL_FILE.fullmatch(name.rsplit("/", 1)[-1]):
            yield archive.read(name).decode("utf-8")
        elif name.endswith(".jar"):
            with ZipFile(BytesIO(archive.read(name))) as nested:
                yield from archive_notices(nested)


def maven_licenses(artifacts, bridge):
    reviewed = json.loads((DATA / "maven.json").read_text())
    components = {}
    for coordinate, filename in artifacts:
        path = Path(filename)
        if path == bridge:
            continue
        if coordinate not in reviewed:
            raise ValueError(f"{coordinate}: review the license of {path.name} in dev/licenses/maven.json")
        components.setdefault(coordinate, set()).add(path)

    for coordinate, paths in sorted(components.items()):
        group, artifact, version = coordinate.split(":")
        license_id, attribution = reviewed[coordinate]
        texts = [attribution]
        for path in sorted(paths, key=lambda p: p.name):
            with ZipFile(path) as archive:
                texts.extend(archive_notices(archive))
        if license_id == "Apache-2.0":
            if not any("TERMS AND CONDITIONS FOR USE" in t for t in texts):
                texts.append((DATA / "Apache-2.0.txt").read_text())
        elif coordinate == "io.nayuki:qrcodegen:1.8.0":
            texts.append((DATA / "qrcodegen-1.8.0.txt").read_text())
        else:
            raise ValueError(f"{coordinate}: provide the full license text")
        yield entry(f"{group}:{artifact}", version, [license_id], texts)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bridge", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--app-version", required=True)
    parser.add_argument("artifacts", nargs="*")
    args = parser.parse_args()
    artifacts = [arg.split("=", 1) for arg in args.artifacts]
    entries = [
        *go_licenses(args.bridge),
        ndk_license(),
        *maven_licenses(artifacts, args.bridge),
        entry("app.avoska", args.app_version, ["MIT"], [(ROOT / "LICENSE").read_text()], name="Avoska"),
    ]
    if len({item["id"] for item in entries}) != len(entries):
        raise ValueError("Duplicate component IDs in the license inventory")
    entries.sort(key=lambda item: (item["id"] != SYNCTHING, item["name"].casefold(), item["id"]))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(entries, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError) as error:
        raise SystemExit(f"Open source licenses: {error}") from error
