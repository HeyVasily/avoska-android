"""Generate the license asset from the bridge and one Android runtime classpath."""
import argparse
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re
from zipfile import ZipFile

from go_source_notices import source_notices, supplemental_notices, unicode_versions
from license_inventory import (
    ALLOWED, DATA, ENGINE, GO_VERSION, GUAVA_ID, NDK_ID, PSL_ID, ROOT, SQLITE_MODULE, SYNCTHING,
    artifacts_by_coordinate, go, go_build, go_modules, maven_unicode_tables, module_directory, packaged_components,
    sqlite_header,
)

LEGAL_FILE = re.compile(r"(license|notice|copying|copyright|patents)([._-].*)?", re.I)


def entry(component, version, licenses, texts, name=None, source=None):
    if not version or not licenses or set(licenses) - ALLOWED or not any(t.strip() for t in texts):
        raise ValueError(f"{component}@{version}: missing or prohibited license ({licenses})")
    result = dict(id=component, name=name or component, version=version,
                  license=" / ".join(licenses), text="\n\n".join(dict.fromkeys(t.strip() for t in texts)))
    if source:
        result["source"] = source
    return result


def with_unicode(licenses, texts, versions):
    if versions:
        version = ", ".join(sorted(versions))
        texts.append(f"Unicode {version} data")
        texts.append((DATA / "Unicode-3.0.txt").read_text())
        licenses.add("Unicode-3.0")
    return sorted(licenses), texts


def bridge_licenses(build, modules, cache, goroot, app_version):
    """Assemble authoritative Go notices from the pinned sources for generation and verification."""
    notices, linked = source_notices(build, cache, goroot)
    unicode = unicode_versions(linked)
    go_license = (goroot / "LICENSE").read_text()
    app_texts = [(ROOT / "LICENSE").read_text()]
    app_licenses, app_credits = supplemental_notices(notices.get(ENGINE, {}), app_texts, go_license)
    yield entry("app.avoska", app_version, sorted({"MPL-2.0"} | app_licenses),
                app_texts + app_credits, name="Avoska")
    reviewed = json.loads((DATA / "go.json").read_text())
    attribution_sources = json.loads((DATA / "go-attribution.json").read_text())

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
        if any(re.search(r"Copyright\s+\[yyyy\]", text, re.I) for text in texts):
            if source := attribution_sources.get(component):
                attribution = next(
                    line.removeprefix("// ") for line in (directory / source).read_text().splitlines()
                    if line.startswith("// Copyright ")
                )
                texts.insert(0, attribution)
            elif not any(path.name.lower().startswith("notice") for path in paths):
                raise ValueError(f"{component}: review the upstream copyright attribution")
        if "Apache-2.0" in licenses and not any("TERMS AND CONDITIONS FOR USE" in t for t in texts):
            texts.append((DATA / "Apache-2.0.txt").read_text())
        return set(licenses), texts

    licenses, texts = license_parts("Go", goroot)
    supplemental, credits = supplemental_notices(notices.get("go", {}), texts, go_license)
    yield entry("go", GO_VERSION,
                *with_unicode(licenses | supplemental, texts + credits, unicode.get("go")),
                name="Go standard library")
    for path, version in sorted(modules.items()):
        directory = module_directory(cache, path, version)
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
        supplemental, credits = supplemental_notices(notices.get(path, {}), texts, go_license)
        result = entry(path, version,
                       *with_unicode(licenses | supplemental, texts + credits, unicode.get(path)),
                       name, source)
        if path == SYNCTHING:
            # The module path lacks a /v2 suffix. Its pseudo-version cannot encode the v2 release tag.
            releases = json.loads((DATA / "syncthing-releases.json").read_text())
            release = releases.get(ref)
            result["displayVersion"] = f"{release} ({ref})" if release else ref
        yield result

        if path == SQLITE_MODULE:
            sqlite_version, header = sqlite_header(cache, version)
            notice = re.search(r"(?s)/\*\n(.*?)\n\*{5,}", header)[1]
            if "disclaims copyright" not in notice:
                raise ValueError("Review the SQLite amalgamation copyright notice")
            yield entry("sqlite", sqlite_version, ["Public Domain"],
                        ["\n".join(line.removeprefix("**").strip() for line in notice.splitlines())],
                        name="SQLite")


def embedded_licenses(psl, native, mpl):
    reviewed = {
        ("bridge", "libgojni.so"): "r30 (16248370)",
        ("androidx.camera:camera-core", "libimage_processing_util_jni.so"): "r27 (12077973)",
        ("androidx.camera:camera-core", "libsurface_util_jni.so"): "r27 (12077973)",
        ("androidx.graphics:graphics-path", "libandroidx.graphics.path.so"): "r27 (12077973)",
    }
    for (owner, filename), version in native.items():
        if reviewed.get((owner, Path(filename).name)) != version:
            raise ValueError(f"{owner}: review native startup notices for {filename} from {version}")
    if native:
        notice = (DATA / "bionic-crt.txt").read_text()
        yield entry(NDK_ID, ", ".join(sorted(set(native.values()))), ["BSD-2-Clause"], [notice],
                    name="Android NDK startup code")

    reviewed_maven = json.loads((DATA / "maven.json").read_text())
    for (component, version), asset in sorted(psl.items()):
        record = reviewed_maven[f"{component}:{version}"]
        metadata = record[2] if len(record) > 2 else {}
        revision = metadata.get("publicSuffixRevision", "")
        if sha256(asset).hexdigest() != metadata.get("publicSuffixSha256") or not re.fullmatch(r"[a-f0-9]{40}", revision):
            raise ValueError(f"{component}:{version}: review the embedded Public Suffix List and its revision")
        notice = (DATA / "public-suffix-list.txt").read_text()
        yield entry(PSL_ID, version, ["MPL-2.0"], [notice, mpl], name="Public Suffix List",
                    source=f"https://github.com/publicsuffix/list/blob/{revision}/public_suffix_list.dat")



def archive_notices(archive):
    for name in sorted(archive.namelist()):
        if not name.endswith("/") and LEGAL_FILE.fullmatch(name.rsplit("/", 1)[-1]):
            yield archive.read(name).decode("utf-8")
        elif name.endswith(".jar"):
            with ZipFile(BytesIO(archive.read(name))) as nested:
                yield from archive_notices(nested)


def maven_licenses(components, unicode, mpl):
    reviewed = json.loads((DATA / "maven.json").read_text())
    for (component, version), paths in sorted(components.items()):
        coordinate = f"{component}:{version}"
        if coordinate not in reviewed:
            raise ValueError(f"{coordinate}: review the license in dev/licenses/maven.json")
        license_id, attribution = reviewed[coordinate][:2]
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
        license_ids = {license_id}
        source = None
        if coordinate == "androidx.camera:camera-core:1.5.3":
            license_ids.add("BSD-3-Clause")
            texts.append((DATA / "libyuv.txt").read_text())
        if component == GUAVA_ID:
            # InternetDomainName carries the Public Suffix List as a compiled table.
            license_ids.add("MPL-2.0")
            texts.extend(("Public Suffix List", (DATA / "public-suffix-list.txt").read_text(), mpl))
            tag, flavor = version.rsplit("-", 1)
            source = (f"https://github.com/google/guava/blob/v{tag}/{'android/' if flavor == 'android' else ''}"
                      "guava/src/com/google/thirdparty/publicsuffix/PublicSuffixPatterns.java")
        versions = [unicode[component]["version"]] if component in unicode else []
        yield entry(component, version, *with_unicode(license_ids, texts, versions), source=source)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bridge", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--app-version", required=True)
    parser.add_argument("artifacts", nargs="*")
    args = parser.parse_args()
    artifacts = artifacts_by_coordinate(args.artifacts, args.bridge)
    psl, native = packaged_components(artifacts, args.bridge)
    build = list(go_build(args.bridge))
    modules = go_modules(build)
    env = json.loads(go("env", "-json", "GOMODCACHE", "GOROOT"))
    cache, goroot = Path(env["GOMODCACHE"]), Path(env["GOROOT"])
    mpl = (module_directory(cache, SYNCTHING, modules[SYNCTHING]) / "LICENSE").read_text()
    entries = [
        *bridge_licenses(build, modules, cache, goroot, args.app_version),
        *embedded_licenses(psl, native, mpl),
        *maven_licenses(artifacts, maven_unicode_tables(artifacts), mpl),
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
