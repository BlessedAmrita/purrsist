# SPDX-License-Identifier: Apache-2.0
"""Shared helpers for the README pictures (how-it-works.svg, features.svg).

Plain SVG rectangles and polygons, in the dashboard's pixel style. The two pixel fonts
are embedded (base64) so the pictures look the same on GitHub as in the dashboard.
Cats and the logo come from the dashboard's own sprite file, so they never drift apart.
The tech glyphs are original pixel drawings, not the projects' official logos.
"""
import base64
import json
import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
FONTS = ROOT / "src/main/resources/web/fonts"
SPRITES = json.loads((ROOT / "src/main/resources/web/sprites.json").read_text())

INK, INK2, INK3 = "#111111", "#333333", "#777777"
STONE, SAND, PAPER, WHITE, ORANGE, PINK, GREY = "#BEB8AD", "#E6E1D7", "#F6F4EE", "#FFFFFF", "#D6803C", "#E8A096", "#D6CFC3"
PAL = {"k": INK, "d": INK2, "w": WHITE, "o": ORANGE, "p": PINK, "g": GREY}

CAT_SIT = SPRITES["sit-1"]
KIBBLE = SPRITES["kibble"]
GLYPHS = {
    "cup": ["........", ".k.k.k..", "..k.k...", "kkkkkk..", "kwwwwkkk", "kwwwwk.k", "kwwwwkkk", ".kkkk..."],
    "snake": ["....kkk.", "...kwkwk", "...kkkk.", "..kk....", ".kk.....", "kk..kkk.", "kk.kk.k.", ".kkk...."],
    "page": ["kkkkk...", "kwwwkk..", "kwkkwkk.", "kwwwwwk.", "kwkkkwk.", "kwwwwwk.", "kwkkkwk.", "kkkkkkk."],
    "braces": ["..kk.kk.", ".k.....k", ".k.....k", "k.......", ".k.....k", ".k.....k", "..kk.kk."],
    "disk": ["kkkkkkk.", "kwkkkwkk", "kwkkkwwk", "kwwwwwwk", "kwkkkkwk", "kwkwwkwk", "kwkkkkwk", "kkkkkkkk"],
    "lock": ["..kkkk..", ".k....k.", ".k....k.", "kkkkkkkk", "kwwwwwwk", "kwwkkwwk", "kwwkkwwk", "kkkkkkkk"],
    "globe": ["..kkkk..", ".kwkkwk.", "kwwkkwwk", "kkkkkkkk", "kwwkkwwk", "kwwkkwwk", ".kwkkwk.", "..kkkk.."],
    "bubble": ["kkkkkkkkk", "kwwwwwwwk", "kwkwkwkwk", "kwwwwwwwk", "kkkkkkkkk", ".kk......", "kk......."],
    "phone": ["kkkkk", "kwwwk", "kwwwk", "kwowk", "kwwwk", "kkkkk", "kkwkk", "kkkkk"],
    "term": ["kkkkkkkk", "kddddddk", "kdwddddk", "kddwdddk", "kdwddddk", "kdddwwdk", "kddddddk", "kkkkkkkk"],
    "gear": ["...kk...", ".k.kk.k.", "..kkkk..", "kkkwwkkk", "kkkwwkkk", "..kkkk..", ".k.kk.k.", "...kk..."],
    "check": ["kkkkkkkk", "kwwwwwwk", "kwwwwwkk", "kwwwwkwk", "kkwwkwwk", "kwkkwwwk", "kwwkwwwk", "kkkkkkkk"],
    "loop": ["..kkkk..", ".k....kk", "k....kkk", "k.......", ".......k", "kkk....k", "kk....k.", "..kkkk.."],
    "key": ["..kkk...", ".kwwwk..", ".kwkwk..", ".kwwwk..", "..kkk...", "...k....", "...kk...", "...k...."],
    "crc": ["kkkkkkkk", "kwwwwwwk", "kwkkwkkk", "kwkwwkwk", "kwkkwkkk", "kwwwwwwk", "kkkkkkkk"],
    "plug": ["..k..k..", "..k..k..", "kkkkkkkk", "kwwwwwwk", "kwwwwwwk", ".kwwwwk.", "..kkkk..", "...kk..."],
    "bolt": [".....kkk", "....kook", "...kook.", "..kook..", ".kookkkk", "kooooook", "kkkkook.", "...kook.",
             "..kook..", ".kook...", ".kok....", ".kk....."],
}

out = []


def add(x):
    out.append(x)


def sprite(rows, x, y, scale=2):
    for yy, row in enumerate(rows):
        i = 0
        while i < len(row):
            j = i + 1
            while j < len(row) and row[j] == row[i]:
                j += 1
            if row[i] in PAL:
                add(f'<rect x="{x + i * scale}" y="{y + yy * scale}" width="{(j - i) * scale}" height="{scale}" fill="{PAL[row[i]]}"/>')
            i = j


def notched(x, y, w, h, n):
    pts = [(x + n, y), (x + w - n, y), (x + w - n, y + n), (x + w, y + n), (x + w, y + h - n), (x + w - n, y + h - n),
           (x + w - n, y + h), (x + n, y + h), (x + n, y + h - n), (x, y + h - n), (x, y + n), (x + n, y + n)]
    return " ".join(f"{a},{b}" for a, b in pts)


def text(x, y, s, size=13, fill=INK, font="px", anchor="start"):
    fam = "'Press Start 2P', monospace" if font == "ps" else "'Pixelify Sans', monospace"
    s = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    add(f'<text x="{x}" y="{y}" font-family="{fam}" font-size="{size}" fill="{fill}" text-anchor="{anchor}">{s}</text>')


def width(s, font="px", size=13):
    return len(s) * (size if font == "ps" else size * 0.62)


def box(x, y, w, h, num, title, fill=WHITE):
    add(f'<polygon points="{notched(x + 8, y + 8, w, h, 4)}" fill="{INK}"/>')
    add(f'<polygon points="{notched(x, y, w, h, 4)}" fill="{INK}"/>')
    add(f'<polygon points="{notched(x + 4, y + 4, w - 8, h - 8, 4)}" fill="{fill}"/>')
    add(f'<rect x="{x + 4}" y="{y + 4}" width="{w - 8}" height="24" fill="{INK}"/>')
    add(f'<rect x="{x + 8}" y="{y + 8}" width="16" height="16" fill="{ORANGE}"/>')
    text(x + 16, y + 21, num, 10, INK, "ps", "middle")
    text(x + 32, y + 21, title, 10, PAPER, "ps")


def chip(x, y, glyph, label, fill=WHITE):
    """A sticker: pixel glyph + label in a 2px notched frame. (x, y) is the top-left."""
    w = int(12 + 18 + width(label) + 8)
    add(f'<polygon points="{notched(x, y, w, 24, 2)}" fill="{INK}"/>')
    add(f'<polygon points="{notched(x + 2, y + 2, w - 4, 20, 2)}" fill="{fill}"/>')
    rows = GLYPHS[glyph]
    sprite(rows, x + 8, y + 12 - len(rows), 2)
    text(x + 30, y + 17, label, 13)
    return w


def stickers(x, y, items):
    for glyph, label in items:
        x += chip(x, y, glyph, label) + 8


def line(points, color=INK, thick=4, dash="8 4", head_end=True, head_start=False):
    d = " ".join(f"{a},{b}" for a, b in points)
    add(f'<polyline points="{d}" fill="none" stroke="{color}" stroke-width="{thick}" stroke-dasharray="{dash}" stroke-linecap="butt" stroke-linejoin="miter"/>')
    if head_end:
        arrow(points[-2], points[-1], color)
    if head_start:
        arrow(points[1], points[0], color)


def arrow(a, b, color):
    """A stepped pixel arrowhead at b, pointing from a to b."""
    (x0, y0), (x1, y1) = a, b
    dx, dy = (x1 > x0) - (x1 < x0), (y1 > y0) - (y1 < y0)
    for i, half in enumerate([2, 6, 10]):
        # each step back from the tip is 4px long and wider
        if dx:
            add(f'<rect x="{x1 - dx * (4 * i + 4) if dx > 0 else x1 + 4 * i}" y="{y1 - half}" width="4" height="{2 * half}" fill="{color}"/>')
        else:
            add(f'<rect x="{x1 - half}" y="{y1 - dy * (4 * i + 4) if dy > 0 else y1 + 4 * i}" width="{2 * half}" height="4" fill="{color}"/>')


def label(x, y, s, anchor="middle"):
    """Line labels sit on a paper-coloured plate so dashes never run through them."""
    w = width(s) + 10
    x0 = x - w / 2 if anchor == "middle" else x - 5
    add(f'<rect x="{x0:.0f}" y="{y - 13}" width="{w:.0f}" height="18" fill="{PAPER}"/>')
    text(x, y, s, 13, INK2, "px", anchor)


def font_face(name, file):
    data = base64.b64encode((FONTS / file).read_bytes()).decode()
    return f"@font-face{{font-family:'{name}';src:url(data:font/woff2;base64,{data}) format('woff2');}}"




def save(path, width, height, description):
    """Writes everything drawn so far as one SVG file."""
    svg = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" width="{width}" '
           f'height="{height}" shape-rendering="crispEdges" role="img" aria-label="{description}">'
           f'<defs><style>{font_face("Press Start 2P", "press-start-2p.woff2")}'
           f'{font_face("Pixelify Sans", "pixelify-sans-400.woff2")}'
           f'text{{font-variant-ligatures:none;}}</style>'
           f'<pattern id="dots" width="16" height="16" patternUnits="userSpaceOnUse">'
           f'<rect width="2" height="2" fill="{SAND}"/></pattern></defs>'
           + "".join(out) + "</svg>")
    path.write_text(svg)
    print(path, len(svg) // 1024, "KB")
