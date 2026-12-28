"""Render the Google Play graphics in docs/store/ from the app's own sources.

    python3 docs/store/render.py [icon] [framed] [readme] [feature] [og] [check]   (default: all)

- icon: icon-512.png, the adaptive launcher icon (ic_launcher_background colour under
  ic_launcher_foreground.xml) converted from the VectorDrawable to SVG and rasterised;
- framed: screenshots/framed/*.png, each plain screenshot under a caption from SHOTS;
- readme: readme/*.webp, small copies of the framed screenshots that the README shows;
- feature: feature-graphic.png, 1024 x 500, from the icon, the name, the tagline and a screenshot;
- og: site/img/og.png, 1200 x 630, the same picture for links to the landing page;
- check: lists every image with its format and size and checks it against Play's rules.

Needs Python 3 with Pillow and Chromium's headless shell (Playwright's `chromium_headless_shell`
or `CHROME=/path/to/chrome-headless-shell`). Downloads Roboto, checked by its SHA-256, into
.build/store/ on first use. The plain screenshots come from docs/store/capture.sh.
"""
import glob
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import xml.etree.ElementTree as ET

from PIL import Image

STORE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(STORE))
RES = os.path.join(REPO, "app", "src", "main", "res")
CACHE = os.path.join(REPO, ".build", "store")
SHOTS_DIR = os.path.join(STORE, "screenshots")

ROBOTO_URL = ("https://raw.githubusercontent.com/google/fonts/6183fc0d26361f6ddfd6f6b7a736e1467c6d8a43/"
              "ofl/roboto/Roboto%5Bwdth,wght%5D.ttf")
ROBOTO_SHA256 = "d7598e12c5dbef095ff8272cfc55da0250bd07fbdecbac8a530b9b277872a134"

# Colours of the app: ic_launcher_background and the light scheme in ui/theme/Theme.kt.
ICON_BG = "#ECE7FF"
PRIMARY = "#2B5FC7"
ON_SURFACE = "#1A1C20"
ON_SURFACE_VARIANT = "#5A5F6B"
PRIMARY_CONTAINER = "#D9E4FB"
DARK_BG = "#111318"
DARK_ON_SURFACE = "#E3E5EA"
DARK_PRIMARY_CONTAINER = "#243352"

TAGLINE = "Files from your computers, always at hand"

# Order on the Play listing: (scene, caption). Keep in sync with capture.sh.
SHOTS = [
    ("store-files", "Tickets, books, apps and films, all at hand"),
    ("store-files-on-device", "Everything you keep works offline"),
    ("store-files-menu", "Open any file in the app you choose"),
    ("store-share", "Send files from the phone to your computers"),
    ("changes-network", "Sync on the networks you choose"),
    ("store-files-syncing", "New files arrive by themselves"),
    ("store-files-search", "Find any file in every folder"),
    ("add-device", "Pair a computer with its QR code"),
]
# The framed screenshots in the README.
README_SHOTS = ("01-store-files", "02-store-files-on-device", "05-changes-network", "06-store-files-syncing")

NS = "{http://schemas.android.com/apk/res/android}"


# ---- Chromium -------------------------------------------------------------------------------
def chrome():
    path = os.environ.get("CHROME")
    if not path:
        found = sorted(glob.glob(os.path.expanduser(
            "~/.cache/ms-playwright/chromium_headless_shell-*/*/chrome-headless-shell")))
        path = found[-1] if found else shutil.which("chrome-headless-shell")
    if not path:
        sys.exit("chrome-headless-shell not found; set CHROME")
    return path


def screenshot(html, width, height, out, alpha=False):
    """Render html at width x height CSS px (device scale 1) into out as PNG."""
    with tempfile.TemporaryDirectory() as tmp:
        page = os.path.join(tmp, "page.html")
        with open(page, "w") as f:
            f.write(html)
        shot = os.path.join(tmp, "shot.png")
        args = [chrome(), "--no-sandbox", "--hide-scrollbars", "--force-device-scale-factor=1",
                f"--window-size={width},{height}", f"--screenshot={shot}"]
        if alpha:
            args.append("--default-background-color=00000000")
        subprocess.run(args + ["file://" + page], check=True, capture_output=True)
        img = Image.open(shot)
        if img.size != (width, height):
            sys.exit(f"{out}: Chromium gave {img.size}, expected {(width, height)}")
        img = img.convert("RGBA" if alpha else "RGB")
        img.save(out, optimize=True)
    print(f"wrote {os.path.relpath(out, REPO)} {width}x{height}")


def roboto():
    path = os.path.join(CACHE, "Roboto.ttf")
    if not os.path.exists(path):
        os.makedirs(CACHE, exist_ok=True)
        data = urllib.request.urlopen(ROBOTO_URL, timeout=60).read()
        if hashlib.sha256(data).hexdigest() != ROBOTO_SHA256:
            sys.exit("Roboto download does not match its SHA-256")
        with open(path, "wb") as f:
            f.write(data)
    return path


def font_css():
    return (f"@font-face {{ font-family: 'Roboto'; src: url('file://{roboto()}'); "
            "font-weight: 100 900; }}\n"
            "html, body { margin: 0; padding: 0; overflow: hidden; }\n"
            "body { font-family: 'Roboto', sans-serif; }\n")


# ---- VectorDrawable to SVG ------------------------------------------------------------------
def svg_colour(c):
    c = c.strip()
    if len(c) == 9:  # #AARRGGBB
        a = int(c[1:3], 16) / 255
        return f"#{c[3:]}", a
    return c, 1.0


class Svg:
    def __init__(self):
        self.defs, self.n = [], 0

    def new_id(self, prefix):
        self.n += 1
        return f"{prefix}{self.n}"

    def paint(self, el, attr):
        """SVG paint for android:fillColor or android:strokeColor, plain or aapt gradient."""
        value = el.get(NS + attr)
        if value is not None:
            colour, alpha = svg_colour(value)
            return colour, alpha
        for aapt in el.findall("{http://schemas.android.com/aapt}attr"):
            if aapt.get("name") != "android:" + attr:
                continue
            g = aapt.find("gradient")
            if g.get(NS + "type") != "linear":
                sys.exit(f"unsupported gradient type {g.get(NS + 'type')}")
            gid = self.new_id("g")
            stops = "".join(
                f'<stop offset="{i.get(NS + "offset")}" stop-color="{svg_colour(i.get(NS + "color"))[0]}" '
                f'stop-opacity="{svg_colour(i.get(NS + "color"))[1]}"/>' for i in g.findall("item"))
            self.defs.append(
                f'<linearGradient id="{gid}" gradientUnits="userSpaceOnUse" '
                f'x1="{g.get(NS + "startX")}" y1="{g.get(NS + "startY")}" '
                f'x2="{g.get(NS + "endX")}" y2="{g.get(NS + "endY")}">{stops}</linearGradient>')
            return f"url(#{gid})", 1.0
        return None, 1.0

    def walk(self, el, out):
        for child in el:
            tag = child.tag
            if tag == "clip-path":
                continue  # handled by the enclosing group
            if tag == "group":
                if any(k in child.attrib for k in (NS + "rotation", NS + "scaleX", NS + "scaleY",
                                                   NS + "translateX", NS + "translateY")):
                    sys.exit("group transforms are not supported")
                clips = child.findall("clip-path")
                inner = []
                self.walk(child, inner)
                for clip in reversed(clips):
                    cid = self.new_id("c")
                    self.defs.append(f'<clipPath id="{cid}"><path d="{clip.get(NS + "pathData")}"/></clipPath>')
                    inner = [f'<g clip-path="url(#{cid})">'] + inner + ["</g>"]
                out.extend(inner)
            elif tag == "path":
                d = child.get(NS + "pathData")
                fill, fill_a = self.paint(child, "fillColor")
                stroke, stroke_a = self.paint(child, "strokeColor")
                attrs = [f'd="{d}"', f'fill="{fill or "none"}"']
                fill_a *= float(child.get(NS + "fillAlpha", "1"))
                if fill and fill_a != 1:
                    attrs.append(f'fill-opacity="{fill_a}"')
                if child.get(NS + "fillType") == "evenOdd":
                    attrs.append('fill-rule="evenodd"')
                if stroke:
                    stroke_a *= float(child.get(NS + "strokeAlpha", "1"))
                    attrs += [f'stroke="{stroke}"', f'stroke-width="{child.get(NS + "strokeWidth", "0")}"',
                              f'stroke-linecap="{child.get(NS + "strokeLineCap", "butt")}"',
                              f'stroke-linejoin="{child.get(NS + "strokeLineJoin", "miter")}"']
                    if stroke_a != 1:
                        attrs.append(f'stroke-opacity="{stroke_a}"')
                out.append(f'<path {" ".join(attrs)}/>')
            else:
                sys.exit(f"unsupported VectorDrawable element {tag}")


def launcher_svg(size):
    """The adaptive icon at full bleed: its background colour under its foreground layer."""
    icon = ET.parse(os.path.join(RES, "mipmap-anydpi", "ic_launcher.xml")).getroot()
    bg_ref = icon.find("background").get(NS + "drawable")
    fg_ref = icon.find("foreground").get(NS + "drawable")
    if bg_ref != "@color/ic_launcher_background" or fg_ref != "@drawable/ic_launcher_foreground":
        sys.exit(f"ic_launcher.xml layers changed: {bg_ref}, {fg_ref}")
    colours = ET.parse(os.path.join(RES, "values", "colors.xml")).getroot()
    bg = next(c.text for c in colours if c.get("name") == "ic_launcher_background")
    if bg.upper() != ICON_BG:
        sys.exit(f"ic_launcher_background is {bg}; update ICON_BG in render.py")
    vd = ET.parse(os.path.join(RES, "drawable", "ic_launcher_foreground.xml")).getroot()
    vw, vh = vd.get(NS + "viewportWidth"), vd.get(NS + "viewportHeight")
    s = Svg()
    body = []
    s.walk(vd, body)
    return "\n".join(
        [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {vw} {vh}" width="{size}" height="{size}">',
         "<defs>"] + s.defs + ["</defs>", f'<rect width="{vw}" height="{vh}" fill="{bg}"/>'] + body + ["</svg>"])


def render_icon():
    html = ("<!doctype html><html><head><style>html,body{margin:0;background:transparent}"
            "svg{display:block}</style></head><body>" + launcher_svg(512) + "</body></html>")
    screenshot(html, 512, 512, os.path.join(STORE, "icon-512.png"), alpha=True)


# ---- Framed screenshots ---------------------------------------------------------------------
def shot_path(scene, theme):
    return os.path.join(SHOTS_DIR, f"{scene}-{theme}.png")


def render_framed():
    out_dir = os.path.join(SHOTS_DIR, "framed")
    os.makedirs(out_dir, exist_ok=True)
    for theme in ("light", "dark"):
        if theme == "light":
            bg = f"linear-gradient(170deg, {ICON_BG} 0%, {PRIMARY_CONTAINER} 100%)"
            ink, frame = ON_SURFACE, "#FFFFFF"
        else:
            bg = f"linear-gradient(170deg, #1E1A33 0%, {DARK_PRIMARY_CONTAINER} 100%)"
            ink, frame = DARK_ON_SURFACE, "#2A2F39"
        for n, (scene, caption) in enumerate(SHOTS, 1):
            src = shot_path(scene, theme)
            if not os.path.exists(src):
                sys.exit(f"missing {os.path.relpath(src, REPO)}; run docs/store/capture.sh")
            html = f"""<!doctype html><html><head><style>{font_css()}
body {{ width: 1080px; height: 1920px; background: {bg}; position: relative; }}
h1 {{ position: absolute; left: 90px; right: 90px; top: 0; height: 330px; margin: 0;
      display: flex; align-items: center; justify-content: center; text-align: center;
      font-size: 68px; line-height: 1.15; font-weight: 700; color: {ink}; letter-spacing: -0.5px;
      text-wrap: balance; }}
.phone {{ position: absolute; left: 140px; top: 330px; width: 800px; height: 1422px;
          padding: 14px; border-radius: 64px; background: {frame};
          box-shadow: 0 24px 60px rgba(20, 24, 60, 0.28); }}
.phone img {{ display: block; width: 800px; height: 1422px; border-radius: 52px; }}
</style></head><body><h1>{caption}</h1>
<div class="phone"><img src="file://{src}"></div></body></html>"""
            screenshot(html, 1080, 1920, os.path.join(out_dir, f"{n:02d}-{scene}-{theme}.png"))


def render_readme():
    out_dir = os.path.join(STORE, "readme")
    os.makedirs(out_dir, exist_ok=True)
    for name in (f"{shot}-{theme}" for shot in README_SHOTS for theme in ("light", "dark")):
        with Image.open(os.path.join(SHOTS_DIR, "framed", name + ".png")) as img:
            img.resize((540, 960), Image.Resampling.LANCZOS).save(os.path.join(out_dir, name + ".webp"), quality=85, method=6)


# ---- Feature graphic ------------------------------------------------------------------------
def render_feature(width=1024, height=500, out=os.path.join(STORE, "feature-graphic.png")):
    icon = os.path.join(STORE, "icon-512.png")
    if not os.path.exists(icon):
        render_icon()
    shot = shot_path("store-files-on-device", "light")
    if not os.path.exists(shot):
        sys.exit(f"missing {os.path.relpath(shot, REPO)}; run docs/store/capture.sh")
    html = f"""<!doctype html><html><head><style>{font_css()}
body {{ width: {width}px; height: {height}px; position: relative;
        background: linear-gradient(120deg, {ICON_BG} 0%, {PRIMARY_CONTAINER} 100%); }}
.art {{ position: absolute; inset: 0; width: 1024px; height: 500px; zoom: {width / 1024}; }}
.icon {{ position: absolute; left: 72px; top: 82px; width: 136px; height: 136px; border-radius: 34px;
         box-shadow: 0 10px 28px rgba(60, 40, 160, 0.22); }}
.name {{ position: absolute; left: 70px; top: 238px; font-size: 92px; font-weight: 700;
         color: {ON_SURFACE}; letter-spacing: -1.5px; line-height: 1; }}
.tag {{ position: absolute; left: 72px; top: 352px; width: 540px; font-size: 32px; line-height: 1.25;
        text-wrap: balance;
        font-weight: 500; color: {PRIMARY}; }}
.phone {{ position: absolute; left: 666px; top: 44px; width: 300px; height: 533px; padding: 8px;
          border-radius: 30px; background: #FFFFFF; box-shadow: 0 18px 44px rgba(20, 24, 60, 0.30); }}
.phone img {{ display: block; width: 300px; height: 533px; border-radius: 22px; }}
</style></head><body><div class="art">
<img class="icon" src="file://{icon}">
<div class="name">Avoska</div>
<div class="tag">{TAGLINE}</div>
<div class="phone"><img src="file://{shot}"></div>
</div></body></html>"""
    screenshot(html, width, height, out)


def render_og():
    render_feature(1200, 630, os.path.join(REPO, "site", "img", "og.png"))


# ---- Play requirements ----------------------------------------------------------------------
def check():
    """Check every image against Play's size and format rules; list them and exit 1 on a miss."""
    problems = []
    images = sorted(glob.glob(os.path.join(STORE, "**", "*.png"), recursive=True))
    for path in images:
        name = os.path.relpath(path, STORE)
        img = Image.open(path)
        w, h = img.size
        size = os.path.getsize(path)
        alpha = "A" in img.getbands()
        bits = {"RGB": 24, "RGBA": 32}.get(img.mode, img.mode)
        print(f"{name}: {img.format} {w}x{h} {img.mode} ({bits}-bit) {size / 1024:.0f} KB")
        if img.format != "PNG":
            problems.append(f"{name}: not a PNG")
        if name == "icon-512.png":
            if (w, h) != (512, 512) or img.mode != "RGBA" or size > 1024 * 1024:
                problems.append(f"{name}: needs a 512x512 32-bit PNG up to 1 MB")
        elif name == "feature-graphic.png":
            if (w, h) != (1024, 500) or alpha or size > 15 * 1024 * 1024:
                problems.append(f"{name}: needs 1024x500 without alpha, up to 15 MB")
        elif name.startswith("screenshots" + os.sep):
            ratio = max(w, h) / min(w, h)
            if alpha or img.mode != "RGB":
                problems.append(f"{name}: needs a 24-bit PNG without alpha")
            if not (320 <= min(w, h) and max(w, h) <= 3840 and ratio <= 2):
                problems.append(f"{name}: sides must be 320 to 3840 px, the long one at most twice the short")
            if (w, h) not in ((1080, 1920), (1920, 1080)) or size > 8 * 1024 * 1024:
                problems.append(f"{name}: expected 1080x1920 (9:16) up to 8 MB")
        else:
            problems.append(f"{name}: unknown image")
    shots = [p for p in images if os.sep + "framed" + os.sep not in p and os.sep + "screenshots" + os.sep in p]
    if not 2 <= len([p for p in shots if p.endswith("-light.png")]) <= 8:
        problems.append("Play takes 2 to 8 phone screenshots per set")
    for p in problems:
        print("ERROR", p)
    if problems:
        sys.exit(1)


if __name__ == "__main__":
    steps = {"icon": render_icon, "framed": render_framed, "readme": render_readme, "feature": render_feature, "og": render_og, "check": check}
    wanted = sys.argv[1:] or list(steps)
    for name in wanted:
        if name not in steps:
            sys.exit(f"unknown step {name}; choose from {', '.join(steps)}")
    for name in wanted:
        steps[name]()
