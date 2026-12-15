"""Verify the packaged license inventory against the resolved build inputs."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re
from zipfile import ZipFile

from generate_licenses import bridge_licenses
from license_inventory import (
    ALLOWED, DATA, GO_VERSION, GUAVA_ID, NDK_ID, PSL_ID, SQLITE_MODULE, artifacts_by_coordinate,
    embedded_components, go, go_build, go_modules, maven_unicode_tables, packaged_components, sqlite_header,
)


def scanned_records(build, modules, cache, goroot, app_version):
    return {
        item["id"]: {"license": item["license"], "sha256": sha256(item["text"].encode("utf-8")).hexdigest()}
        for item in bridge_licenses(build, modules, cache, goroot, app_version)
    }


def validate(expected, generated, packaged, reviewed=None, scanned=None):
    if packaged != generated:
        raise ValueError("packaged license JSON differs from the generated inventory")
    found = {}
    for item in json.loads(packaged):
        component = item["id"]
        if component in found:
            raise ValueError(f"{component}: duplicate license entry")
        if not item["text"].strip() or set(item["license"].split(" / ")) - ALLOWED:
            raise ValueError(f"{component}: missing or prohibited license")
        for records, label in ((reviewed, "reviewed record"), (scanned, "linked sources")):
            if records is None or component not in records:
                continue
            record = records[component]
            if "version" in record and item["version"] != record["version"]:
                raise ValueError(f"{component}: version differs from the {label}")
            if item["license"] != record["license"]:
                raise ValueError(f"{component}: license differs from the {label}")
            if sha256(item["text"].encode("utf-8")).hexdigest() != record["sha256"]:
                raise ValueError(f"{component}: notice text differs from the {label}")
            if "source" in record and item.get("source") != record["source"]:
                raise ValueError(f"{component}: source differs from the {label}")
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
        packaged_build = [
            (abi, archive.read(f"{args.prefix}lib/{abi}/libgojni.so"), info)
            for abi, _, info in build
        ]
        scanned = scanned_records(packaged_build, modules, cache, goroot, args.app_version)
        unicode_go = {component for component, record in scanned.items()
                      if "Unicode-3.0" in record["license"].split(" / ")}
        dex = [archive.read(name) for name in archive.namelist()
               if re.fullmatch(re.escape(args.prefix) + r"(?:dex/)?classes\d*\.dex", name)]
        for component, table in unicode_tables.items():
            if not any(table["dexMarker"].encode() in file for file in dex):
                raise ValueError(f"{component}: missing reviewed Unicode mapping data from packaged DEX")
    if list(psl.values()) != ([actual_psl] if actual_psl is not None else []):
        raise ValueError("packaged Public Suffix List differs from the resolved artifacts")
    for _, version in psl:
        expected[PSL_ID] = version
    # The app packages the ABIs built by its Syncthing bridge.
    bridge_abis = {abi for abi, _, _ in build}
    expected_native = {
        name.removeprefix("jni/"): version
        for (_, name), version in native.items()
        if name.split("/")[1] in bridge_abis
    }
    if expected_native != {name.removeprefix("lib/"): version for name, version in actual_native.items()}:
        raise ValueError("packaged native libraries differ from the resolved Android artifacts")
    if actual_native:
        expected[NDK_ID] = ", ".join(sorted(set(actual_native.values())))

    required = {"go", NDK_ID, *unicode_go, *unicode_tables}
    if "androidx.camera:camera-core" in expected:
        required.add("androidx.camera:camera-core")
    if GUAVA_ID in expected:
        required.add(GUAVA_ID)
    if psl:
        required.add(PSL_ID)
    reviewed = json.loads((DATA / "reviewed-notices.json").read_text())
    if missing := required - reviewed.keys():
        raise ValueError(f"missing reviewed notice records: {sorted(missing)}")
    for component in unicode_go | unicode_tables.keys():
        if "Unicode-3.0" not in reviewed[component]["license"].split(" / "):
            raise ValueError(f"{component}: reviewed notice must include the Unicode license")
    count = validate(expected, args.inventory.read_bytes(), actual, reviewed, scanned)
    print(f"licenses: {args.archive.name} carries all {count} resolved components")


if __name__ == "__main__":
    try:
        main()
    except (OSError, KeyError, ValueError) as error:
        raise SystemExit(f"Open source licenses: {error}") from error
