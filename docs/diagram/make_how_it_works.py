# SPDX-License-Identifier: Apache-2.0
"""Draws docs/img/how-it-works.svg, the README diagram.

Run from the repository root:  python3 docs/diagram/make_how_it_works.py
"""
from pixel import *  # noqa: F401,F403  (the shared pixel helpers and colours)

W, H = 960, 830

# ------------------------------------------------------------------ the picture
add(f'<rect width="{W}" height="{H}" fill="{PAPER}"/>')
add(f'<rect width="{W}" height="{H}" fill="url(#dots)"/>')
text(24, 40, "HOW PURRSIST WORKS", 18, INK, "ps")
text(24, 66, "Write it down, then do it. Kill it at any moment: it lands where it left off.", 15, INK2)

# Two ways in, both numbered 1: a job file run by the Java worker, or your own Python script.
YOU = (24, 144, 192, 136)
SCRIPT = (24, 352, 192, 176)
WORKER = (336, 144, 288, 232)
LLM = (744, 128, 192, 128)
SCRIPTS = (744, 296, 192, 136)
DISK = (336, 448, 288, 152)
DASH = (744, 528, 192, 144)

# lines go first so boxes and stickers sit on top of them
line([(216, 204), (332, 204)])
label(276, 194, "job.yaml")
line([(628, 192), (740, 192)], head_start=True)
label(684, 182, "ask / answer")
line([(628, 352), (740, 352)])
label(684, 342, "run + key")
line([(628, 576), (740, 576)], head_start=True)
label(684, 566, "read / write")
# your script writes the same run folder itself, by the same rule
line([(220, 488), (332, 488)], ORANGE, 8, "8 4", head_end=True)
label(276, 476, "same format")
text(120, 324, "OR", 13, INK, "ps", "middle")
# the one rule, in orange: the log is written and fsynced before anything happens
line([(480, 380), (480, 444)], ORANGE, 8, "8 4", head_end=True)

# 1. you
box(*YOU, "1", "JOB.YAML")
x, y = YOU[0] + 16, YOU[1] + 52
for s in ["purrsist run job.yaml", "purrsist approve", "purrsist cancel", "purrsist resume --all"]:
    text(x, y, "> " + s, 13, INK)
    y += 18

# 1, the other way in: your own agent loop, with the Python SDK inside it
box(*SCRIPT, "1", "YOUR SCRIPT")
y = SCRIPT[1] + 50
for s in ["> python agent.py", "@workflow, @step on", "your own loop and", "your own LLM calls", "rerun = resume"]:
    text(SCRIPT[0] + 16, y, s, 13)
    y += 18

# 2. the worker and its loop
box(*WORKER, "2", "WORKER")
steps = ["Read the log, rebuild state", "Ask the LLM, or replay its answer", "Write the intent",
         "Risky? Wait for your approval", "Run it with an idempotency key", "Write the result. Loop."]
y = WORKER[1] + 44
for i, s in enumerate(steps):
    add(f'<rect x="{WORKER[0] + 16}" y="{y}" width="16" height="16" fill="{ORANGE if i in (2, 5) else INK}"/>')
    text(WORKER[0] + 24, y + 12, str(i + 1), 8, WHITE, "ps", "middle")
    text(WORKER[0] + 40, y + 13, s, 13)
    y += 26
# loop-back arrow down the right side
add(f'<rect x="{WORKER[0] + WORKER[2] - 20}" y="{WORKER[1] + 52}" width="4" height="{26 * 5}" fill="{STONE}"/>')
for i, half in enumerate([2, 6]):
    add(f'<rect x="{WORKER[0] + WORKER[2] - 18 - half}" y="{WORKER[1] + 48 + 4 * i}" width="{2 * half}" height="4" fill="{STONE}"/>')

# the cat sits on the worker, the kill bolt strikes it
sprite(CAT_SIT, WORKER[0] + 196, WORKER[1] - 51, 3)
sprite(GLYPHS["bolt"], 640, 72, 4)
text(680, 96, "kill -9", 13, INK, "ps")
text(680, 114, "anytime", 13, INK2)

# 3. the LLM
box(*LLM, "3", "LLM")
y = LLM[1] + 50
for s in ["Gemini, or Groq, Ollama", "(OpenAI-compatible),", "or a scripted demo LLM"]:
    text(LLM[0] + 16, y, s, 13)
    y += 18

# 4. your scripts
box(*SCRIPTS, "4", "TOOLS")
y = SCRIPTS[1] + 50
for s in ["scripts: same key?", "  reuse the result", "MCP: unsure if it ran?", "  ask you first"]:
    text(SCRIPTS[0] + 16, y, s, 13)
    y += 18
for i in range(3):
    sprite(KIBBLE, 640 + i * 28, 362, 2)

# 5. the log on disk
box(*DISK, "5", "RUN FOLDER runs/<id>/")
y = DISK[1] + 50
text(DISK[0] + 16, y, "steps.wal, the log:", 13)
for s in ['9f3c01aa {"seq":41,"type":"TOOL_INTENT"...}', '51be7c02 {"seq":42,"type":"TOOL_RESULT"...}',
          "approvals.jsonl  control.jsonl"]:
    y += 18
    text(DISK[0] + 16, y, s, 12, INK2)
label(546, 420, "append + fsync, THEN act", "start")

# 6. the dashboard
box(*DASH, "6", "DASHBOARD")
y = DASH[1] + 50
for s in ["live runs, results,", "report preview,", "approve on phone", "token + localhost"]:
    text(DASH[0] + 16, y, s, 13)
    y += 18
sprite(GLYPHS["phone"], DASH[0] + 150, DASH[1] + 44, 5)
stickers(SCRIPT[0] + 12, SCRIPT[1] + SCRIPT[3] - 14, [("snake", "Python SDK")])

# stickers: which technology does which job
stickers(YOU[0] + 12, YOU[1] + YOU[3] - 14, [("term", "Java 21 CLI")])
chip(226, 216, "page", "SnakeYAML")
stickers(WORKER[0] + 12, WORKER[1] + WORKER[3] - 14, [("cup", "Java 21"), ("braces", "Jackson")])
chip(652, 204, "globe", "HTTPS")
stickers(LLM[0] + 12, LLM[1] + LLM[3] - 14, [("bubble", "java.net.http")])
chip(650, 382, "key", "idem key")
stickers(SCRIPTS[0] + 12, SCRIPTS[1] + SCRIPTS[3] - 14, [("snake", "Python")])
chip(SCRIPTS[0] + 12, SCRIPTS[1] + SCRIPTS[3] + 14, "gear", "ProcessBuilder")
chip(SCRIPTS[0] + 12, SCRIPTS[1] + SCRIPTS[3] + 44, "plug", "MCP over stdio")
chip(380, 400, "disk", "fsync")
stickers(DISK[0] + 12, DISK[1] + DISK[3] - 14, [("crc", "CRC32 per line"), ("lock", "file lock")])
stickers(DASH[0] + 12, DASH[1] + DASH[3] - 14, [("globe", "JDK HttpServer")])
chip(DASH[0] + 12, DASH[1] + DASH[3] + 14, "braces", "plain JS, strict CSP")

# 7. the proof strip
cx, cy, cw, ch = 24, 754, 912, 56
add(f'<polygon points="{notched(cx, cy, cw, ch, 4)}" fill="{INK}"/>')
text(cx + 16, cy + 33, "7 CI", 10, ORANGE, "ps")
x = cx + 88
for glyph, s in [("loop", "GitHub Actions"), ("gear", "Maven"), ("check", "JUnit + pytest"),
                 ("bolt", "kill -9 benchmarks: 0 duplicates")]:
    x += chip(x, cy + 16, glyph, s, SAND) + 10

save(ROOT / "docs/img/how-it-works.svg", W, H,
     "How Purrsist works: two ways in, a job.yaml run by the Java worker or your own Python script using "
     "the SDK; both write the same run folder. The worker writes every step to a log on disk before doing it, "
     "asks the LLM, runs your scripts and MCP tools with idempotency keys, and waits for approval on risky "
     "steps; the dashboard reads the log.")
