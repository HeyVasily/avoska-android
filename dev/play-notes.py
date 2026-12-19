#!/usr/bin/env python3
"""Print the Google Play release notes of a release: docs/releases/vN.N.N.md without its title.

Play takes at most 500 characters per language. Longer notes keep the leading items that fit and
end with a link to the full notes; the script fails when not even the first item fits.
Usage: play-notes.py <notes.md> <URL of the full notes>
"""
import sys

LIMIT = 500


def size(text):
    # UTF-16 code units: never fewer than the characters Play counts.
    return len(text.encode("utf-16-le")) // 2


def play_notes(markdown, url):
    lines = markdown.splitlines()
    if lines and lines[0].startswith("# "):
        lines = lines[1:]
    text = "\n".join(lines).strip()
    if not text:
        raise ValueError("the release notes are empty")
    if size(text) <= LIMIT:
        return text
    # An item is a list entry or a paragraph, with its continuation lines.
    items = []
    for line in lines:
        if not line.strip():
            items.append(None)
        elif line.startswith("- ") or not items or items[-1] is None:
            items.append(line.strip())
        else:
            items[-1] += " " + line.strip()
    items = [item for item in items if item]
    more = f"Full notes: {url}"
    kept = []
    for item in items:
        if size("\n".join(kept + [item, more])) > LIMIT:
            break
        kept.append(item)
    if not kept:
        raise ValueError(f"the first item of the release notes and the link exceed {LIMIT} characters")
    return "\n".join(kept + [more])


def main():
    path, url = sys.argv[1:]
    with open(path, encoding="utf-8") as f:
        markdown = f.read()
    try:
        print(play_notes(markdown, url))
    except ValueError as e:
        print(f"{path}: {e}; Google Play takes {LIMIT} characters", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
