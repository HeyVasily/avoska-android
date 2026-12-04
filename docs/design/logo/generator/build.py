"""Rebuild the logo SVG, the adaptive icon layers and the store icon SVG."""
import os
import sys

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(__file__))
import shapely
from shapely.geometry import Polygon, LineString, MultiPolygon
from shapely.ops import unary_union

import logo as L
from emit import to_svg, to_vd

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "..", ".."))
OUT = os.path.join(REPO, ".build", "logo")

SAFE_R = 29.0  # 4 dp inside the 33 dp radius of the 66 dp safe zone
BOUND_C = (626.0, 652.2)
BOUND_R = 542.2
S = SAFE_R / BOUND_R
FG_M = (S, 0, 0, S, 54 - BOUND_C[0] * S, 54 - BOUND_C[1] * S)
ID = (1, 0, 0, 1, 0, 0)

BACKGROUND = "#ECE7FF"  # ic_launcher_background in app/src/main/res/values/colors.xml


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(text)


# ---- colour logo -------------------------------------------------------------
nodes = L.scene()
logo_svg = to_svg(nodes, ID, "66 76 1120 1120", title="Avoska")
write(f"{REPO}/docs/design/logo/avoska-logo.svg", logo_svg)

write(f"{REPO}/app/src/main/res/drawable/ic_launcher_foreground.xml",
      to_vd(nodes, FG_M, "Avoska logo: a string bag with a folder, a photo, a document and a cloud."))


# ---- monochrome silhouette ---------------------------------------------------
def poly(path):
    rings = [Polygon(p) for p, _ in path.polylines()]
    return unary_union([r.buffer(0) for r in rings])


def lines(path, width):
    return unary_union([LineString(p).buffer(width / 2, cap_style="round", join_style="round")
                        for p, _ in path.polylines()])


GAP = 30
base = poly(L.silhouette).difference(poly(L.hole))
below = poly(L.below_rim)
opening = poly(L.opening)
rim = lines(L.rim, L.MESH_W)

net = lines(L.mesh, L.MESH_W)
# Keep a solid band along the outline below the rim; the net and the rim end inside it.
inner = base.buffer(-L.BORDER)
band_zone = poly(L.border_clip)
net = net.intersection(inner)
rim_cut = rim.difference(band_zone.intersection(base.difference(inner)))
front = base.intersection(below).difference(net).difference(rim_cut)

# Contents, back to front; each upper shape cuts a gap into the ones below.
folder = poly(L.folder_frame)
photo = poly(L.photo_outer)
doc = poly(L.doc_outer)
cloud = poly(L.cloud)
stack = [folder, photo, doc, cloud]
cut = []
for i, shape in enumerate(stack):
    for upper in stack[i + 1:]:
        shape = shape.difference(upper.buffer(GAP / 2))
    cut.append(shape)
photo_m = cut[1].difference(poly(L.photo_sun.transform(L.rot(-17, L.PX, L.PY))))
doc_m = cut[2].difference(lines(L.doc_lines.transform(L.rot(17, L.DX, L.DY)), 24))
contents = unary_union([cut[0], photo_m, doc_m, cut[3]]).difference(below).difference(rim.buffer(GAP / 2 - L.MESH_W / 2))
contents_hull = unary_union(stack).buffer(GAP / 2)
handle = base.difference(below).difference(opening).difference(rim_cut).difference(contents_hull)
mono = unary_union([front, handle, contents])
mono = shapely.affinity.affine_transform(mono, [S, 0, 0, S, FG_M[4], FG_M[5]]).simplify(0.03)


def poly_d(geom):
    parts = []
    geoms = geom.geoms if isinstance(geom, MultiPolygon) else [geom]
    for g in geoms:
        for ring in [g.exterior, *g.interiors]:
            c = list(ring.coords)[:-1]
            f = lambda v: f"{v:.2f}".rstrip("0").rstrip(".")
            parts.append("M" + " ".join(f"{f(x)},{f(y)}" for x, y in c) + "Z")
    return "".join(parts)


mono_d = poly_d(mono)
write(f"{REPO}/app/src/main/res/drawable/ic_launcher_monochrome.xml", f'''<?xml version="1.0" encoding="utf-8"?>
<!-- Avoska logo silhouette for themed icons: the net and the contents are cut out. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#FFFFFF"
        android:fillType="evenOdd"
        android:pathData="{mono_d}" />
</vector>
''')

# ---- store icon source: the launcher icon at 512 px on its background ---------
write(f"{OUT}/avoska-store-512.svg", to_svg(nodes, FG_M, "0 0 108 108", size=512, prec=2, background=BACKGROUND))
print(f"wrote {OUT}/avoska-store-512.svg")

