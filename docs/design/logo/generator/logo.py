"""Avoska logo scene in the 1254 x 1254 space of avoska-logo.png."""
import math

from geom import Path, spline, line, polygon, rrect, circle, rot, apply

CX = 626.0


def mirror(pts):
    return [(2 * CX - x, y) for x, y in pts]


def grad(p1, p2, stops):
    return {"p1": p1, "p2": p2, "stops": stops}


def fill(path, paint, evenodd=False, alpha=1.0):
    return {"t": "path", "d": path, "fill": paint, "evenodd": evenodd, "alpha": alpha}


def stroke(path, color, width, alpha=1.0):
    return {"t": "path", "d": path, "stroke": color, "sw": width, "alpha": alpha}


def group(clip, children):
    return {"t": "group", "clip": clip, "children": children}


# Outline of handle and body, one closed shape (left side top to bottom).
LEFT = [(560, 117), (494, 146), (438, 198), (378, 296), (334, 392), (292, 482), (258, 552),
        (234, 615), (222, 668), (200, 715), (182, 780), (178, 845), (190, 925), (220, 1000),
        (265, 1055), (360, 1124), (465, 1152)]
OUTLINE = [(CX, 110)] + LEFT + [(CX, 1161)] + mirror(LEFT)[::-1]
silhouette = spline(OUTLINE)

HOLE_L = [(568, 176), (524, 202), (482, 250), (455, 300), (436, 350), (423, 400), (414, 440)]
hole = spline([(CX, 164)] + HOLE_L + [(520, 428), (CX, 424), (732, 428)] + mirror(HOLE_L)[::-1])

OPEN_L = [(414, 436), (378, 482), (330, 560), (286, 640), (252, 700), (292, 772), (400, 832)]
opening = spline(OPEN_L + [(CX, 856)] + mirror(OPEN_L)[::-1] + [(732, 424), (CX, 420), (520, 424)])

RIM = [(192, 668), (250, 765), (380, 836), (CX, 862), (872, 836), (1002, 765), (1060, 668)]
rim = spline(RIM, closed=False)
below_rim = Path(rim.segs + [("L", (1120, 668)), ("L", (1120, 1260)), ("L", (132, 1260)),
                             ("L", (132, 668)), ("Z",)])

BAG = grad((210, 520), (1040, 760), [(0, "#AA28FD"), (0.47, "#5A46FB"), (1, "#0472FD")])
INTERIOR = grad((400, 0), (860, 0), [(0, "#5A18D6"), (1, "#0738E0")])
WHITE = "#FFFFFF"

# Folder.
folder_frame = Path([
    ("M", (474, 720)), ("L", (474, 398)),
    ("C", (474, 373), (494, 352), (519, 352)),
    ("L", (628, 352)),
    ("C", (642, 352), (652, 358), (660, 370)),
    ("L", (668, 383)),
    ("L", (765, 385)),
    ("C", (790, 385), (810, 405), (810, 430)),
    ("L", (810, 720)), ("Z",)])
folder_inner = Path([
    ("M", (505, 720)), ("L", (505, 414)),
    ("C", (505, 400), (516, 389), (530, 389)),
    ("L", (606, 389)),
    ("C", (616, 389), (622, 394), (628, 403)),
    ("L", (636, 416)),
    ("L", (752, 417)),
    ("C", (766, 417), (778, 429), (778, 443)),
    ("L", (778, 720)), ("Z",)])

# Cards, drawn upright at their top-left corner, then rotated about it.
CARD_W, CARD_H = 206, 330


def card(x, y, angle, inner_paint, extras):
    m = rot(angle, x, y)
    outer = rrect(x, y, CARD_W, CARD_H, 32).transform(m)
    inner = rrect(x + 18, y + 18, CARD_W - 36, CARD_H - 36, 16).transform(m)
    g = dict(inner_paint)
    g["p1"] = apply(m, (x + g["p1"][0], y + g["p1"][1]))
    g["p2"] = apply(m, (x + g["p2"][0], y + g["p2"][1]))
    nodes = [fill(outer, "#F8F6FF"), fill(inner, g)]
    for e in extras:
        e = dict(e)
        e["d"] = e["d"].transform(m)
        nodes.append(e)
    return nodes, outer, inner


PX, PY = 285, 527
photo_sun = circle(PX + 150, PY + 66, 25)
photo_mount = polygon((PX + 18, PY + 312), (PX + 18, PY + 250), (PX + 84, PY + 112),
                      (PX + 140, PY + 172), (PX + 166, PY + 140), (PX + 188, PY + 180),
                      (PX + 188, PY + 312))
photo_nodes, photo_outer, photo_inner = card(
    PX, PY, -17,
    grad((0, 20), (0, 270), [(0, "#E6D3FC"), (1, "#9466F8")]),
    [fill(photo_sun, "#8A5BFB"), fill(photo_mount, "#7A48F7")])

DX, DY = 770, 480
doc_lines = (line((DX + 36, DY + 44), (DX + 160, DY + 44))
             + line((DX + 36, DY + 96), (DX + 150, DY + 96))
             + line((DX + 36, DY + 148), (DX + 118, DY + 148)))
doc_nodes, doc_outer, doc_inner = card(
    DX, DY, 17,
    grad((0, 20), (0, 270), [(0, "#ECEBFD"), (1, "#B3BBF9")]),
    [stroke(doc_lines, "#94A2F9", 24)])

# Cloud: three lobes on a base.
cloud = (circle(402, 764, 84) + circle(632, 708, 158) + circle(838, 768, 100)
         + rrect(402, 740, 436, 108, 0))
CLOUD = grad((640, 560), (430, 850), [(0, "#FCFBFF"), (1, "#D2B8FA")])
swoosh = Path([
    ("M", (596, 856)),
    ("C", (640, 814), (680, 784), (712, 767)),
    ("C", (762, 731), (852, 706), (906, 738)),
    ("C", (954, 766), (952, 836), (934, 868)),
    ("L", (596, 868)), ("Z",)])
SWOOSH = grad((610, 0), (930, 0), [(0, "#6B63F7"), (1, "#2F7CFF")])

# Mesh: diagonals drawn flat, then wrapped around the round bag.
WRAP_R = 650.0


def wrapped(p0, p1, n=8):
    pts = []
    for i in range(n + 1):
        t = i / n
        x = p0[0] + (p1[0] - p0[0]) * t
        y = p0[1] + (p1[1] - p0[1]) * t
        dx = max(-WRAP_R * 1.5, min(WRAP_R * 1.5, x - CX))
        pts.append((CX + WRAP_R * math.sin(dx / WRAP_R), y))
    return spline(pts, closed=False)


MESH_X, MESH_Y, MESH_DX, MESH_DY = 604, 865, 132, 108
mesh = Path()
for k in range(-4, 5):
    u = MESH_X + 2 * MESH_DX * k
    for sgn in (1, -1):
        t0, t1 = (560 - MESH_Y) / MESH_DY, (1260 - MESH_Y) / MESH_DY
        mesh += wrapped((u + sgn * MESH_DX * t0, 560), (u + sgn * MESH_DX * t1, 1260))
MESH_W = 34
BORDER = 40
# Border band: inside the silhouette, from just above the rim downwards.
rim_up = spline([(x, y - MESH_W) for x, y in RIM], closed=False)
border_clip = Path(rim_up.segs + [("L", (1120, 668 - MESH_W)), ("L", (1120, 1260)), ("L", (132, 1260)),
                                  ("L", (132, 668 - MESH_W)), ("Z",)])


def scene():
    return [
        fill(silhouette + hole, BAG, evenodd=True),
        fill(opening, INTERIOR),
        fill(folder_frame, grad((474, 0), (810, 0), [(0, "#8F30FC"), (1, "#4C4BFC")])),
        fill(folder_inner, grad((0, 392), (0, 650), [(0, "#D3C4FB"), (1, "#A08FF6")])),
        *photo_nodes,
        *doc_nodes,
        fill(cloud, CLOUD),
        group(cloud, [fill(swoosh, SWOOSH)]),
        group(below_rim, [fill(silhouette, BAG)]),
        group(silhouette, [
            group(below_rim, [stroke(mesh, WHITE, MESH_W)]),
            stroke(rim, WHITE, MESH_W),
        ]),
        group(silhouette, [group(border_clip, [stroke(silhouette, BAG, 2 * BORDER)])]),
    ]
