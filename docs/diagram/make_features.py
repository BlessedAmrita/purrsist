# SPDX-License-Identifier: Apache-2.0
"""Draws docs/img/features.svg, the "what it does" cards at the top of the README.

Run from the repository root:  python3 docs/diagram/make_features.py
"""
from pixel import *  # noqa: F401,F403  (the shared pixel helpers and colours)

W, H = 960, 452
CARD_W, CARD_H, GAP, LEFT, TOP = 288, 184, 24, 24, 40

CARDS = [
    ("CRASH-SAFE", SPRITES["sleep-1"], 3, ["Kill it anytime.", "It wakes up exactly", "where it stopped."]),
    ("NEVER TWICE", SPRITES["canOpen"], 4, ["Every action has a key,", "so no step or report", "is ever done twice."]),
    ("YOU APPROVE", SPRITES["sit-1"], 3, ["Risky steps wait for", "your yes, on the", "dashboard or CLI."]),
    ("MCP TOOLS", GLYPHS["plug"], 6, ["Any MCP server,", "allow-listed. Unsure", "if it ran? It asks."]),
    ("SEE IT ANYWHERE", SPRITES["logo"], 3, ["Browser, phone or", "terminal: one cat", "per run, live."]),
    ("CRASH-TESTED", GLYPHS["bolt"], 5, ["501 random kill -9s:", "0 duplicates,", "0 changed reports."]),
]

add(f'<rect width="{W}" height="{H}" fill="{PAPER}"/>')
add(f'<rect width="{W}" height="{H}" fill="url(#dots)"/>')
text(LEFT, 26, "WHAT IT DOES", 12, INK2, "ps")

for i, (title, art, scale, lines) in enumerate(CARDS):
    x = LEFT + (i % 3) * (CARD_W + GAP)
    y = TOP + (i // 3) * (CARD_H + GAP)
    box(x, y, CARD_W, CARD_H, str(i + 1), title)
    art_h = len(art) * scale
    sprite(art, x + 18, y + 36 + (60 - art_h), scale)  # bottom-aligned in a 60 px slot
    for j, line in enumerate(lines):
        text(x + 18, y + 124 + j * 18, line, 14)

save(ROOT / "docs/img/features.svg", W, H,
     "What Purrsist does: crash-safe runs that resume where they stopped; idempotency keys so nothing is done "
     "twice; approvals for risky steps; MCP tools that ask before repeating an unsure call; a live view in the "
     "browser, on a phone or in the terminal; crash-tested with 501 random kills and 0 duplicates.")
