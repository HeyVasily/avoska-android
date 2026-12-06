"""Verify the packaged license inventory against the resolved build inputs."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re
from zipfile import ZipFile

from go_source_notices import linked_files, unicode_versions
from license_inventory import (
    ALLOWED, DATA, GO_VERSION, NDK_ID, PSL_ID, SQLITE_MODULE, artifacts_by_coordinate,
    embedded_components, go, go_build, go_modules, maven_unicode_tables, packaged_components, sqlite_header,
)


def validate(expected, generated, packaged, reviewed=None):
    if packaged != generated:
        raise ValueError("packaged license JSON differs from the generated inventory")
    reviewed = reviewed or {}
    found = {}
    for item in json.loads(packaged):
        component = item["id"]
        if component in found:
            raise ValueError(f"{component}: duplicate license entry")
        if not item["text"].strip() or set(item["license"].split(" / ")) - ALLOWED:
            raise ValueError(f"{component}: missing or prohibited license")
        if component in reviewed:
            record = reviewed[component]
            if item["license"] != record["license"]:
                raise ValueError(f"{component}: license differs from the reviewed record")
            if sha256(item["text"].encode("utf-8")).hexdigest() != record["sha256"]:
                raise ValueError(f"{component}: notice text differs from the reviewed record")
            if "source" in record and item.get("source") != record["source"]:
                raise ValueError(f"{component}: source differs from the reviewed record")
        found[component] = item["version"]
    if found != expected:
        missing = sorted(expected.items() - found.items())
        unexpected = sorted(found.items() - expected.items())
        raise ValueError(f"missing components or versions: {missing}; unexpected: {unexpected}")
    return len(found)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bridge", required=True, type=Path)
    parser.add_argument("--inventory", required=True, type=Path)
    parser.add_argument("--app-version", required=True)
    parser.add_argument("--archive", required=True, type=Path)
    parser.add_argument("--prefix", default="")
    parser.add_argument("artifacts", nargs="*")
    args = parser.parse_args()
    artifacts = artifacts_by_coordinate(args.artifacts, args.bridge)
    build = list(go_build(args.bridge))
    modules = go_modules(build)
    env = json.loads(go("env", "-json", "GOMODCACHE", "GOROOT"))
    cache, goroot = Path(env["GOMODCACHE"]), Path(env["GOROOT"])
    expected = dict(artifacts.keys())
    expected.update(modules, go=GO_VERSION)
    expected["app.avoska"] = args.app_version
    if SQLITE_MODULE in modules:
        expected["sqlite"], _ = sqlite_header(cache, modules[SQLITE_MODULE])

    psl, native = packaged_components(artifacts, args.bridge)
    unicode_tables = maven_unicode_tables(artifacts)
    with ZipFile(args.archive) as archive:
        actual = archive.read(f"{args.prefix}assets/open-source-licenses.json")
        actual_psl, actual_native = embedded_components(archive, args.prefix)
        unicode_go = unicode_versions({
            (component, source)
            for abi, _, info in build
            for component, _, source in linked_files(
                abi, archive.read(f"{args.prefix}lib/{abi}/libgojni.so"), info, cache, goroot,
            )
        })
        dex = [archive.read(name) for name in archive.namelist()
               if re.fullmatch(re.escape(args.prefix) + r"(?:dex/)?classes\d*\.dex", name)]
        for component, table in unicode_tables.items():
            if not any(table["dexMarker"].encode() in file for file in dex):
                raise ValueError(f"{component}: missing reviewed Unicode mapping data from packaged DEX")
    if list(psl.values()) != ([actual_psl] if actual_psl is not None else []):
        raise ValueError("packaged Public Suffix List differs from the resolved artifacts")
    for _, version in psl:
        expected[PSL_ID] = version
    expected_native = {name.removeprefix("jni/"): version for (_, name), version in native.items()}
    if expected_native != {name.removeprefix("lib/"): version for name, version in actual_native.items()}:
        raise ValueError("packaged native libraries differ from the resolved Android artifacts")
    if actual_native:
        expected[NDK_ID] = ", ".join(sorted(set(actual_native.values())))

    required = {"go", NDK_ID, *unicode_go, *unicode_tables}
    if psl:
        required.add(PSL_ID)
    reviewed = json.loads((DATA / "reviewed-notices.json").read_text())
    if missing := required - reviewed.keys():
        raise ValueError(f"missing reviewed notice records: {sorted(missing)}")
    for component in unicode_go.keys() | unicode_tables.keys():
        if "Unicode-3.0" not in reviewed[component]["license"].split(" / "):
            raise ValueError(f"{component}: reviewed notice must include the Unicode license")
    count = validate(expected, args.inventory.read_bytes(), actual, reviewed)
    print(f"licenses: {args.archive.name} carries all {count} resolved components")


if __name__ == "__main__":
    try:
        main()
    except (OSError, KeyError, ValueError) as error:
        raise SystemExit(f"Open source licenses: {error}") from error
