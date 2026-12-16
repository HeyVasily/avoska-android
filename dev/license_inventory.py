"""Read the build inputs independently of the generated license JSON."""
from hashlib import sha256
from io import BytesIO
import json
import os
from pathlib import Path
import re
import struct
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "dev/licenses"
ALLOWED = {
    "Apache-2.0", "BSD-1-Clause", "BSD-2-Clause", "BSD-3-Clause", "ISC", "MIT",
    "MPL-2.0", "Public Domain", "SunPro", "Unicode-3.0",
}
SYNCTHING = "github.com/syncthing/syncthing"
ENGINE = "github.com/HeyVasily/avoska-android/engine"
SQLITE_MODULE = "github.com/mattn/go-sqlite3"
PSL_ASSET = "assets/PublicSuffixDatabase.list"
PSL_ID = "publicsuffix.org/list"
NDK_ID = "android-bionic-crt"
GUAVA_ID = "com.google.guava:guava"
GO_VERSION = re.search(r"^go (\S+)$", (ROOT / "engine/go.mod").read_text(), re.M)[1]


def go(*args, **settings):
    return subprocess.check_output(
        ("go", *args), cwd=ROOT / "engine",
        env={**os.environ, "GOTOOLCHAIN": f"go{GO_VERSION}", **settings}, text=True,
    )


def module_directory(cache, name, version):
    escaped = re.sub(r"[A-Z]", lambda match: "!" + match[0].lower(), name)
    return cache / f"{escaped}@{version}"


def go_build(bridge):
    """Return each ABI image and its actual Go build metadata."""
    with ZipFile(bridge) as aar, TemporaryDirectory() as tmp:
        for abi in ("arm64-v8a", "x86_64"):
            image = aar.read(f"jni/{abi}/libgojni.so")
            binary = Path(tmp) / "libgojni.so"
            binary.write_bytes(image)
            info = json.loads(go("version", "-m", "-json", str(binary)))
            if info["GoVersion"] != f"go{GO_VERSION}":
                raise ValueError(f"{abi}: expected Go {GO_VERSION}, found {info['GoVersion']}")
            yield abi, image, info


def go_modules(build):
    modules = {}
    for _, _, info in build:
        for dependency in info["Deps"]:
            if dependency["Path"] == ENGINE:
                continue
            module = dependency.get("Replace") or dependency
            name, version = module["Path"], module["Version"]
            if not module.get("Sum"):
                raise ValueError(f"{name}@{version}: expected a checksummed Go module")
            if name in modules and modules[name] != version:
                raise ValueError(f"{name}: both bridge ABIs must use the same module version")
            modules[name] = version
    if SYNCTHING not in modules:
        raise ValueError("Bridge build metadata is missing Syncthing")
    return modules


def sqlite_header(cache, version):
    header = (module_directory(cache, SQLITE_MODULE, version) / "sqlite3-binding.h").read_text()
    version = re.search(r'^#define SQLITE_VERSION\s+"([^"]+)"', header, re.M)[1]
    return version, header


def artifacts_by_coordinate(artifacts, bridge):
    components = {}
    for arg in artifacts:
        coordinate, filename = arg.split("=", 1)
        path = Path(filename)
        if path != bridge:
            group, artifact, version = coordinate.split(":")
            components.setdefault((f"{group}:{artifact}", version), set()).add(path)
    return components


def elf_section(image, wanted):
    # Both the ELF header and section table use the ABI's ELF class.
    if image[:4] != b"\x7fELF" or image[5] != 1 or image[4] not in (1, 2):
        raise ValueError("Expected a little-endian ELF library")
    wide = image[4] == 2
    table = struct.unpack_from("<Q" if wide else "<I", image, 40 if wide else 32)[0]
    entry_size, count, string_index = struct.unpack_from("<HHH", image, 58 if wide else 46)

    def section(index):
        offset = table + entry_size * index
        name = struct.unpack_from("<I", image, offset)[0]
        start, size = struct.unpack_from("<QQ" if wide else "<II", image, offset + (24 if wide else 16))
        return name, start, size

    _, start, size = section(string_index)
    names = image[start:start + size]
    for index in range(count):
        name, start, size = section(index)
        if names[name:names.index(b"\0", name)].decode() == wanted:
            return memoryview(image)[start:start + size]
    raise ValueError(f"ELF library is missing {wanted}")


def ndk_version(image):
    note = elf_section(image, ".note.android.ident")
    if bytes(note[:20]) != struct.pack("<III8s", 8, 132, 1, b"Android\0"):
        raise ValueError("Review the Android ELF identification note format")
    release = bytes(note[24:88]).split(b"\0", 1)[0].decode()
    build = bytes(note[88:152]).split(b"\0", 1)[0].decode()
    if not re.fullmatch(r"r\d+[a-z]?", release) or not build.isdigit():
        raise ValueError("Expected an NDK release and build number")
    return f"{release} ({build})"


def embedded_components(archive, prefix=""):
    """Read the separately licensed assets and startup objects in an AAR or app."""
    names = archive.namelist()
    psl = archive.read(prefix + PSL_ASSET) if prefix + PSL_ASSET in names else None
    libraries = {
        name.removeprefix(prefix): ndk_version(archive.read(name))
        for name in names
        if re.fullmatch(re.escape(prefix) + r"(?:jni|lib)/[^/]+/[^/]+\.so", name)
    }
    return psl, libraries


def packaged_components(artifacts, bridge):
    psl = {}
    native = {}
    for owner, paths in [(("bridge", ""), {bridge}), *artifacts.items()]:
        for path in sorted(paths, key=lambda p: p.name):
            with ZipFile(path) as archive:
                data, libraries = embedded_components(archive)
            if data is not None:
                psl[owner] = data
            native.update({(owner[0], name): version for name, version in libraries.items()})
    return psl, native


def maven_unicode_tables(artifacts):
    reviewed = json.loads((DATA / "maven.json").read_text())
    tables = {}
    for (component, version), paths in sorted(artifacts.items()):
        record = reviewed.get(f"{component}:{version}", [])
        table = record[2].get("unicodeTable") if len(record) > 2 else None
        if not table:
            continue
        nested_jar, filename = table["entry"].split("!/")
        for path in sorted(paths, key=lambda p: p.name):
            with ZipFile(path) as aar:
                if nested_jar not in aar.namelist():
                    continue
                with ZipFile(BytesIO(aar.read(nested_jar))) as jar:
                    if filename in jar.namelist():
                        data = jar.read(filename)
                        if sha256(data).hexdigest() != table["sha256"] or table["dexMarker"].encode() not in data:
                            raise ValueError(f"{component}:{version}: review its Unicode table")
                        tables[component] = table
        if component not in tables:
            raise ValueError(f"{component}:{version}: missing its reviewed Unicode table")
    return tables
