"""Emit a scene as SVG or Android VectorDrawable with transforms baked in."""
from geom import apply


def _num(v, prec):
    s = f"{v:.{prec}f}".rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


class Emitter:
    def __init__(self, m, prec):
        self.m, self.prec, self.n = m, prec, 0

    def grad_pts(self, g):
        p1, p2 = apply(self.m, g["p1"]), apply(self.m, g["p2"])
        return [_num(v, self.prec) for v in (*p1, *p2)]


def to_svg(nodes, m, view_box, size=None, prec=1, title=None, background=None):
    e = Emitter(m, prec)
    defs, body = [], []
    scale = m[0]

    def paint(p):
        if isinstance(p, str):
            return p
        e.n += 1
        gid = f"g{e.n}"
        x1, y1, x2, y2 = e.grad_pts(p)
        stops = "".join(f'<stop offset="{o}" stop-color="{c}"/>' for o, c in p["stops"])
        defs.append(f'<linearGradient id="{gid}" gradientUnits="userSpaceOnUse" '
                    f'x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}">{stops}</linearGradient>')
        return f"url(#{gid})"

    def walk(ns, out, ind):
        for nd in ns:
            if nd["t"] == "group":
                e.n += 1
                cid = f"c{e.n}"
                defs.append(f'<clipPath id="{cid}"><path d="{nd["clip"].transform(m).d(prec)}"/></clipPath>')
                out.append(f'{ind}<g clip-path="url(#{cid})">')
                walk(nd["children"], out, ind + "  ")
                out.append(f"{ind}</g>")
            else:
                d = nd["d"].transform(m).d(prec)
                a = f' opacity="{nd["alpha"]}"' if nd.get("alpha", 1) != 1 else ""
                if "stroke" in nd:
                    out.append(f'{ind}<path d="{d}" fill="none" stroke="{paint(nd["stroke"])}" '
                               f'stroke-width="{_num(nd["sw"] * scale, prec)}" '
                               f'stroke-linecap="round" stroke-linejoin="round"{a}/>')
                else:
                    fr = ' fill-rule="evenodd"' if nd.get("evenodd") else ""
                    out.append(f'{ind}<path d="{d}" fill="{paint(nd["fill"])}"{fr}{a}/>')

    walk(nodes, body, "  ")
    wh = f' width="{size}" height="{size}"' if size else ""
    head = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{view_box}"{wh}>']
    if title:
        head.append(f"  <title>{title}</title>")
    if background:
        x, y, w, h = view_box.split()
        head.append(f'  <rect x="{x}" y="{y}" width="{w}" height="{h}" fill="{background}"/>')
    return "\n".join(head + ["  <defs>"] + ["    " + d for d in defs] + ["  </defs>"] + body + ["</svg>", ""])


def to_vd(nodes, m, comment, prec=2):
    e = Emitter(m, prec)
    scale = m[0]
    out = []

    def grad_xml(g, attr, ind):
        x1, y1, x2, y2 = e.grad_pts(g)
        lines = [f'{ind}<aapt:attr name="{attr}">',
                 f'{ind}    <gradient',
                 f'{ind}        android:type="linear"',
                 f'{ind}        android:startX="{x1}"',
                 f'{ind}        android:startY="{y1}"',
                 f'{ind}        android:endX="{x2}"',
                 f'{ind}        android:endY="{y2}">']
        for o, c in g["stops"]:
            lines.append(f'{ind}        <item android:offset="{o}" android:color="{c}" />')
        lines += [f"{ind}    </gradient>", f"{ind}</aapt:attr>"]
        return lines

    def walk(ns, ind):
        for nd in ns:
            if nd["t"] == "group":
                out.append(f"{ind}<group>")
                out.append(f'{ind}    <clip-path android:pathData="{nd["clip"].transform(m).d(prec)}" />')
                walk(nd["children"], ind + "    ")
                out.append(f"{ind}</group>")
                continue
            d = nd["d"].transform(m).d(prec)
            attrs = [f'android:pathData="{d}"']
            inner = []
            if "stroke" in nd:
                if isinstance(nd["stroke"], str):
                    attrs.append(f'android:strokeColor="{nd["stroke"]}"')
                else:
                    inner = grad_xml(nd["stroke"], "android:strokeColor", ind + "    ")
                attrs += [f'android:strokeWidth="{_num(nd["sw"] * scale, prec)}"',
                          'android:strokeLineCap="round"', 'android:strokeLineJoin="round"']
                if nd.get("alpha", 1) != 1:
                    attrs.append(f'android:strokeAlpha="{nd["alpha"]}"')
            else:
                if isinstance(nd["fill"], str):
                    attrs.append(f'android:fillColor="{nd["fill"]}"')
                else:
                    inner = grad_xml(nd["fill"], "android:fillColor", ind + "    ")
                if nd.get("evenodd"):
                    attrs.append('android:fillType="evenOdd"')
                if nd.get("alpha", 1) != 1:
                    attrs.append(f'android:fillAlpha="{nd["alpha"]}"')
            a = f"\n{ind}    ".join(attrs)
            if inner:
                out.append(f"{ind}<path\n{ind}    {a}>")
                out.extend(inner)
                out.append(f"{ind}</path>")
            else:
                out.append(f"{ind}<path\n{ind}    {a} />")

    walk(nodes, "    ")
    head = ['<?xml version="1.0" encoding="utf-8"?>',
            f"<!-- {comment} -->",
            '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
            '    xmlns:aapt="http://schemas.android.com/aapt"',
            '    android:width="108dp"',
            '    android:height="108dp"',
            '    android:viewportWidth="108"',
            '    android:viewportHeight="108">']
    return "\n".join(head + out + ["</vector>", ""])
