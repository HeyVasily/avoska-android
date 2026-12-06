"""Verify the packaged license inventory against the resolved build inputs."""
import argparse
import json
from pathlib import Path
from zipfile import ZipFile

from license_inventory import (
    ALLOWED, GO_VERSION, NDK_ID, PSL_ID, SQLITE_MODULE, artifacts_by_coordinate,
    embedded_components, go, go_build, go_modules, packaged_components, sqlite_header,
)


def validate(expected, generated, packaged):
    if packaged != generated:
        raise ValueError("packaged license JSON differs from the generated inventory")
    found = {}
    for item in json.loads(packaged):
        component = item["id"]
        if component in found:
            raise ValueError(f"{component}: duplicate license entry")
        if not item["text"].strip() or set(item["license"].split(" / ")) - ALLOWED:
            raise ValueError(f"{component}: missing or prohibited license")
        found[component] = item["version"]
    if found != expected:
        missing = sorted(expected.items() - found.items())
        unexpected = sorted(found.items() - expected.items())
        raise ValueError(f"missing components or versions: {missing}; unexpected: {unexpected}")
    return len(found)


def check_toolchain_notice(packaged):
    entries = json.loads(packaged)
    toolchain = next(item for item in entries if item["id"] == "go")
    required = ("runtime/memmove_amd64.s", "Lucent Technologies", "Vita Nuova Holdings",
                "Portions Copyright 2009 The Go Authors", "Permission is hereby granted",
                "OUT OF OR IN CONNECTION WITH THE SOFTWARE")
    if "MIT" not in toolchain["license"].split(" / ") or not all(
        text in toolchain["text"] for text in required
    ):
        raise ValueError("Go runtime: missing the amd64 memmove MIT notice")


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
    modules = go_modules(go_build(args.bridge))
    expected = dict(artifacts.keys())
    expected.update(modules, go=GO_VERSION)
    expected["app.avoska"] = args.app_version
    if SQLITE_MODULE in modules:
        cache = Path(go("env", "GOMODCACHE").strip())
        expected["sqlite"], _ = sqlite_header(cache, modules[SQLITE_MODULE])

    psl, native = packaged_components(artifacts, args.bridge)
    with ZipFile(args.archive) as archive:
        actual = archive.read(f"{args.prefix}assets/open-source-licenses.json")
        actual_psl, actual_native = embedded_components(archive, args.prefix)
    if list(psl.values()) != ([actual_psl] if actual_psl is not None else []):
        raise ValueError("packaged Public Suffix List differs from the resolved artifacts")
    for _, version in psl:
        expected[PSL_ID] = version
    expected_native = {name.removeprefix("jni/"): version for (_, name), version in native.items()}
    if expected_native != {name.removeprefix("lib/"): version for name, version in actual_native.items()}:
        raise ValueError("packaged native libraries differ from the resolved Android artifacts")
    if actual_native:
        expected[NDK_ID] = ", ".join(sorted(set(actual_native.values())))

    count = validate(expected, args.inventory.read_bytes(), actual)
    check_toolchain_notice(actual)
    print(f"licenses: {args.archive.name} carries all {count} resolved components")


if __name__ == "__main__":
    try:
        main()
    except (OSError, KeyError, ValueError) as error:
        raise SystemExit(f"Open source licenses: {error}") from error
