"""Find file-level notices in the pinned Go toolchain code used by the bridge."""
from hashlib import sha256
import json
import re
import struct

from license_inventory import DATA, elf_section, go

COMMENT = re.compile(r"(?m)^(?:[ \t]*//[^\n]*\n)+|^[ \t]*/\*.*?\*/", re.S)
NOTICE = re.compile(r"copyright|public domain|redistribution and use|permission is hereby granted", re.I)


def linked_sources(abi, image, goroot):
    # The Go linker emits paths used in stack traces even when ELF symbols are stripped.
    table = elf_section(image, ".gopclntab")
    if bytes(table[:6]) != bytes.fromhex("f1ffffff0000") or table[7] != 8:
        raise ValueError(f"{abi}: review the Go PC-line table format")
    start, end = struct.unpack_from("<QQ", table, 48)
    names = bytes(table[start:end]).split(b"\0")
    src = goroot / "src"
    sources = {
        src / path for name in names if name
        if not (path := name.decode()).startswith(("/", "..")) and (src / path).is_file()
    }
    # The Go file table has no C frames. Ask the same toolchain for the cgo runtime sources.
    arch = {"arm64-v8a": "arm64", "x86_64": "amd64"}[abi]
    cgo = json.loads(go("list", "-json=Dir,CFiles,HFiles,SFiles", "runtime/cgo",
                       GOOS="android", GOARCH=arch, CGO_ENABLED="1"))
    sources.update(src / "runtime/cgo" / name
                   for kind in ("CFiles", "HFiles", "SFiles") for name in cgo.get(kind, []))
    if src / f"runtime/memmove_{arch}.s" not in sources:
        raise ValueError(f"{abi}: Go file table is missing runtime memmove")
    return sources


def file_notices(path):
    for match in COMMENT.finditer(path.read_text()):
        lines = [re.sub(r"^\s*(?://|/\*|\*/|\*) ?", "", line)
                 for line in match[0].strip().splitlines()]
        block = "\n".join(lines).strip()
        relevant = [line for line in block.splitlines() if NOTICE.search(line)]
        if any(not re.fullmatch(r"Copyright (?:\([cC]\) )?\d{4} The Go Authors\. All rights reserved\.", line)
               for line in relevant):
            sun = re.search(r"(?s)Copyright \(C\) \d{4} by Sun Microsystems, Inc\..*?is preserved\.", block)
            yield sun[0] if sun else block


def toolchain_notices(build, goroot):
    reviewed = json.loads((DATA / "go-toolchain.json").read_text())
    paths = set().union(*(linked_sources(abi, image, goroot) for abi, image, _ in build))
    licenses, texts = set(), []
    for path in sorted(paths):
        name = path.relative_to(goroot / "src")
        for notice in file_notices(path):
            digest = sha256(notice.encode()).hexdigest()
            if digest not in reviewed:
                raise ValueError(f"Go {name}: review notice (SHA-256 {digest})")
            licenses.add(reviewed[digest])
            texts.append(f"{name}\n\n{notice}")
    return licenses, texts
