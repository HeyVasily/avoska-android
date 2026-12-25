#!/usr/bin/env python3
"""The landing page (site/index.html): its links and images to own files resolve.

Own files are relative paths, the page's own address and this repository's files on GitHub.
Links to other sites are not fetched.
"""
import re
import sys
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote, urldefrag

ROOT = Path(__file__).resolve().parent.parent
SITE = ROOT / "site"
OWN = "https://heyvasily.com/avoska-android/"
REPO = "https://github.com/HeyVasily/avoska-android/blob/master/"


class Page(HTMLParser):
    def __init__(self, text):
        super().__init__()
        self.ids, self.links = set(), []
        self.feed(text)

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        self.ids.add(attrs.get("id"))
        self.links += [attrs[name] for name in ("href", "src", "srcset") if name in attrs]
        if re.match("https?://", attrs.get("content") or ""):
            self.links.append(attrs["content"])


page = Page((SITE / "index.html").read_text())
broken = []
for link in page.links:
    path, anchor = urldefrag(link)
    if path.startswith(REPO):
        ok = (ROOT / unquote(path.removeprefix(REPO))).is_file()
    elif re.match("https?://", path) and not path.startswith(OWN):
        continue
    else:
        # A path from the root would miss /avoska-android/ on the published site.
        target = (SITE / unquote(path.removeprefix(OWN) or "index.html")).resolve()
        ok = not path.startswith("/") and target.is_relative_to(SITE) and target.is_file()
        ok = ok and (not anchor or anchor in page.ids)
    if not ok:
        broken.append(link)
for link in broken:
    print(f"::error file=site/index.html::does not resolve: {link!r}")
sys.exit(1 if broken or not page.links else 0)
