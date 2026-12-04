"""Path geometry helpers: absolute M/L/C/Z paths, affine transforms, flattening."""
import math

K = 0.5522847498  # cubic circle constant


class Path:
    def __init__(self, segs=None):
        self.segs = segs or []  # ('M',p) ('L',p) ('C',c1,c2,p) ('Z',)

    def __add__(self, other):
        return Path(self.segs + other.segs)

    def transform(self, m):
        a, b, c, d, e, f = m
        def tp(p):
            return (a * p[0] + c * p[1] + e, b * p[0] + d * p[1] + f)
        out = []
        for s in self.segs:
            out.append((s[0],) + tuple(tp(p) for p in s[1:]))
        return Path(out)

    def d(self, prec=2):
        def n(v):
            s = f"{v:.{prec}f}".rstrip("0").rstrip(".")
            return "0" if s in ("-0", "") else s
        def pt(p):
            return f"{n(p[0])},{n(p[1])}"
        parts = []
        for s in self.segs:
            if s[0] == "Z":
                parts.append("Z")
            else:
                parts.append(s[0] + " ".join(pt(p) for p in s[1:]))
        return " ".join(parts)

    def polylines(self, steps=24):
        """Flatten into a list of (points, closed)."""
        res, cur, closed = [], None, False
        for s in self.segs:
            if s[0] == "M":
                if cur:
                    res.append((cur, closed))
                cur, closed = [s[1]], False
            elif s[0] == "L":
                cur.append(s[1])
            elif s[0] == "C":
                p0 = cur[-1]
                c1, c2, p3 = s[1], s[2], s[3]
                for i in range(1, steps + 1):
                    t = i / steps
                    mt = 1 - t
                    x = mt**3 * p0[0] + 3 * mt * mt * t * c1[0] + 3 * mt * t * t * c2[0] + t**3 * p3[0]
                    y = mt**3 * p0[1] + 3 * mt * mt * t * c1[1] + 3 * mt * t * t * c2[1] + t**3 * p3[1]
                    cur.append((x, y))
            elif s[0] == "Z":
                closed = True
        if cur:
            res.append((cur, closed))
        return res


def mat_mul(m1, m2):
    """m1 after m2."""
    a1, b1, c1, d1, e1, f1 = m1
    a2, b2, c2, d2, e2, f2 = m2
    return (a1 * a2 + c1 * b2, b1 * a2 + d1 * b2,
            a1 * c2 + c1 * d2, b1 * c2 + d1 * d2,
            a1 * e2 + c1 * f2 + e1, b1 * e2 + d1 * f2 + f1)


def rot(deg, cx=0, cy=0):
    r = math.radians(deg)
    c, s = math.cos(r), math.sin(r)
    return (c, s, -s, c, cx - c * cx + s * cy, cy - s * cx - c * cy)


def scale_translate(s, tx, ty):
    return (s, 0, 0, s, tx, ty)


def apply(m, p):
    a, b, c, d, e, f = m
    return (a * p[0] + c * p[1] + e, b * p[0] + d * p[1] + f)


def spline(points, closed=True, tension=1.0):
    """Catmull-Rom through points as cubic Beziers."""
    n = len(points)
    segs = [("M", points[0])]
    rng = range(n) if closed else range(n - 1)
    for i in rng:
        p0 = points[(i - 1) % n] if (closed or i > 0) else points[i]
        p1 = points[i]
        p2 = points[(i + 1) % n]
        p3 = points[(i + 2) % n] if (closed or i + 2 < n) else p2
        t = tension / 6
        c1 = (p1[0] + (p2[0] - p0[0]) * t, p1[1] + (p2[1] - p0[1]) * t)
        c2 = (p2[0] - (p3[0] - p1[0]) * t, p2[1] - (p3[1] - p1[1]) * t)
        segs.append(("C", c1, c2, p2))
    if closed:
        segs.append(("Z",))
    return Path(segs)


def line(*pts):
    segs = [("M", pts[0])] + [("L", p) for p in pts[1:]]
    return Path(segs)


def polygon(*pts):
    return Path(line(*pts).segs + [("Z",)])


def rrect(x, y, w, h, r):
    k = r * (1 - K)
    return Path([
        ("M", (x + r, y)), ("L", (x + w - r, y)),
        ("C", (x + w - k, y), (x + w, y + k), (x + w, y + r)),
        ("L", (x + w, y + h - r)),
        ("C", (x + w, y + h - k), (x + w - k, y + h), (x + w - r, y + h)),
        ("L", (x + r, y + h)),
        ("C", (x + k, y + h), (x, y + h - k), (x, y + h - r)),
        ("L", (x, y + r)),
        ("C", (x, y + k), (x + k, y), (x + r, y)),
        ("Z",)])


def circle(cx, cy, r):
    k = r * K
    return Path([
        ("M", (cx + r, cy)),
        ("C", (cx + r, cy + k), (cx + k, cy + r), (cx, cy + r)),
        ("C", (cx - k, cy + r), (cx - r, cy + k), (cx - r, cy)),
        ("C", (cx - r, cy - k), (cx - k, cy - r), (cx, cy - r)),
        ("C", (cx + k, cy - r), (cx + r, cy - k), (cx + r, cy)),
        ("Z",)])


def quad(p0, c, p1):
    """Quadratic as a cubic, open."""
    c1 = (p0[0] + 2 / 3 * (c[0] - p0[0]), p0[1] + 2 / 3 * (c[1] - p0[1]))
    c2 = (p1[0] + 2 / 3 * (c[0] - p1[0]), p1[1] + 2 / 3 * (c[1] - p1[1]))
    return Path([("M", p0), ("C", c1, c2, p1)])
