// SPDX-License-Identifier: Apache-2.0
// Purrsist dashboard. Plain JavaScript, no framework.
//
// Security rule: run data is ALWAYS inserted with textContent or SVG attributes,
// never innerHTML, because tool arguments and reports come from an LLM and must be
// treated as untrusted text. No inline styles either: the page's Content Security
// Policy forbids them, so all styling lives in app.css.
//
// Art: everything in the scene is pixel art on a 200 x 80 grid (130 x 80 on phones),
// drawn as SVG rectangles with crisp edges. The calico cat, kibble and can are sprites:
// one string per row, one character per pixel (see PAL for the colours).
"use strict";

const token = new URLSearchParams(location.search).get("token") || "";
const $ = (id) => document.getElementById(id);
const SVG_NS = "http://www.w3.org/2000/svg";
const PIXEL_FONT = "Press Start 2P, monospace";
const C = { ink: "#111111", ink2: "#333333", ink3: "#777777", stone: "#BEB8AD", sand: "#E6E1D7", paper: "#F6F4EE", orange: "#D6803C" };
const PAL = { k: C.ink, d: C.ink2, w: "#FFFFFF", o: C.orange, p: "#E8A096", g: "#D6CFC3" };

/** Pixel sprites, one string per row. Loaded from /sprites.json, which the terminal view shares. */
let SPRITES = null;

let currentRun = null;
let lastSeq = 0;
let sceneKey = "";
let detailSeq = -1;

// ------------------------------------------------------------------ helpers

function h(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined && text !== null) node.textContent = text;
  return node;
}

function s(tag, attrs, parent) {
  const node = document.createElementNS(SVG_NS, tag);
  for (const [k, v] of Object.entries(attrs || {})) node.setAttribute(k, v);
  if (parent) parent.appendChild(node);
  return node;
}

async function api(path, options = {}) {
  const res = await fetch("/api/" + path, {
    ...options,
    headers: { "X-Purrsist-Token": token, ...(options.headers || {}) },
  });
  const body = await res.json();
  if (!res.ok) {
    const err = new Error(body.error || "HTTP " + res.status);
    err.status = res.status;
    throw err;
  }
  return body;
}

function notice(message) {
  $("notice").hidden = !message;
  $("notice").textContent = message || "";
}

const pct = (x) => Math.max(0, Math.min(100, Math.round(x)));

// ------------------------------------------------------------------ run state

// The server works out each run's state, progress, budgetUsed and weight (RunView),
// so this page and `purrsist watch` always agree. The page only decides how to show them.

const STATE_LABEL = {
  running: "Running", waiting: "Waiting for you", interrupted: "Interrupted",
  completed: "Completed", failed: "Failed", cancelled: "Cancelled",
};

const POSE = { running: "leap", waiting: "sit", interrupted: "sleep", completed: "sit", failed: "fall", cancelled: "sleep" };

// ------------------------------------------------------------------ pixel sprites

/** The sprite for a pose at a weight: 0 light, 1 normal, 2 heavy. */
function catRows(pose, chub) {
  return SPRITES[pose + "-" + (chub ?? 1)];
}

/** Draws rows of pixel characters; runs of the same colour become one rectangle. */
function sprite(parent, rows, x, y, cls) {
  // An animated sprite gets an outer group for the CSS animation, because a CSS transform
  // would replace the inner group's translate attribute instead of adding to it.
  const holder = cls ? s("g", { class: cls }, parent) : parent;
  const g = s("g", { transform: `translate(${x} ${y})` }, holder);
  rows.forEach((row, yy) => {
    let i = 0;
    while (i < row.length) {
      let j = i + 1;
      while (j < row.length && row[j] === row[i]) j++;
      if (PAL[row[i]]) s("rect", { x: i, y: yy, width: j - i, height: 1, fill: PAL[row[i]] }, g);
      i = j;
    }
  });
  return g;
}

/** A small crisp SVG holding one sprite, for cards and legends. */
function spriteIcon(rows, label) {
  const w = Math.max(...rows.map((r) => r.length));
  const svg = s("svg", { viewBox: `-1 -1 ${w + 2} ${rows.length + 2}`, role: "img", "aria-label": label, "shape-rendering": "crispEdges" });
  sprite(svg, rows, 0, 0);
  return svg;
}

function catIcon(pose, chub, label) {
  return spriteIcon(catRows(pose, chub), label);
}

function px(parent, x, y, w, hgt, fill) {
  return s("rect", { x: Math.round(x), y: Math.round(y), width: Math.round(w), height: Math.round(hgt), fill }, parent);
}

function pixelText(parent, x, y, size, text, fill, anchor) {
  const t = s("text", { x, y, "font-family": PIXEL_FONT, "font-size": size, fill: fill || C.ink, "text-anchor": anchor || "start" }, parent);
  t.textContent = text;
  return t;
}

// ------------------------------------------------------------------ the scene

// 200 pixels wide on a computer, 130 on a phone, always 80 tall. Laid out for 200 and scaled.
const H = 80;
let W = 200;
let f = 1;
const BASE_ROOFS = [
  { x: 0, w: 66, top: 58 },
  { x: 76, w: 58, top: 62 },
  { x: 144, w: 56, top: 57 },
];
let ROOFS = BASE_ROOFS;

function layout() {
  W = window.innerWidth < 640 ? 130 : 200;
  f = W / 200;
  ROOFS = BASE_ROOFS.map((r) => ({ x: Math.round(r.x * f), w: Math.round(r.w * f), top: r.top }));
  ROOFS[ROOFS.length - 1].w = W - ROOFS[ROOFS.length - 1].x;
  $("scene").setAttribute("viewBox", `0 0 ${W} ${H}`);
}

/** The y where things stand at x: the top of the parapet, 4 pixels above the roof. */
function roofAt(x) {
  for (const r of ROOFS) if (x >= r.x && x <= r.x + r.w) return r.top - 4;
  return null;
}

function building(svg, bx, top, bw, fill, windowFill) {
  const x = Math.round(bx * f);
  const w = Math.max(6, Math.round(bw * f));
  px(svg, x, top, w, H - top, fill);
  for (let wy = top + 3; wy < 60; wy += 4) {
    for (let wx = x + 2; wx < x + w - 2; wx += 3) px(svg, wx, wy, 1, 2, windowFill);
  }
}

function skyline(svg) {
  px(svg, 0, 0, W, H, C.sand);
  const far = [[6, 36, 14], [22, 28, 12], [36, 42, 16], [56, 26, 10], [70, 34, 16], [92, 22, 12],
    [108, 36, 18], [128, 30, 12], [146, 24, 12], [160, 38, 16], [180, 30, 16]];
  far.forEach(([x, t, w]) => building(svg, x, t, w, "#D4CEC3", "#E3DED4"));
  const mid = [[14, 46, 20], [50, 40, 14], [98, 44, 22], [124, 34, 14], [168, 42, 20]];
  mid.forEach(([x, t, w]) => building(svg, x, t, w, C.stone, "#A9A398"));

  // water tower
  const tx = Math.round(131 * f);
  px(svg, tx - 4, 26, 8, 5, C.ink3);
  px(svg, tx - 3, 25, 6, 1, C.ink3);
  px(svg, tx - 1, 24, 2, 1, C.ink3);
  px(svg, tx - 3, 31, 1, 3, C.ink3);
  px(svg, tx + 2, 31, 1, 3, C.ink3);

  // the vertical sign
  const sx = Math.round(115 * f);
  px(svg, sx - 3, 50, 1, 8, C.ink2);
  px(svg, sx + 2, 50, 1, 8, C.ink2);
  px(svg, sx - 5, 8, 10, 43, C.ink);
  px(svg, sx - 4, 9, 8, 41, C.paper);
  "PURRSIST".split("").forEach((ch, i) => pixelText(svg, sx, 14.5 + i * 4.8, 4.5, ch, C.ink, "middle"));

  // the rooftops the cat travels across
  for (const r of ROOFS) {
    px(svg, r.x, r.top, r.w, H - r.top, C.ink);
    px(svg, r.x, r.top + 4, r.w, 1, C.ink2);
    px(svg, r.x, r.top - 4, r.w, 1, C.ink);
    for (let p = r.x + 1; p < r.x + r.w; p += 4) px(svg, p, r.top - 4, 1, 4, C.ink);
    for (let wy = r.top + 8; wy < H; wy += 5) {
      for (let wx = r.x + 3; wx < r.x + r.w - 3; wx += 6) px(svg, wx, wy, 3, 2, C.ink2);
    }
  }
}

function hud(svg, run, state, budget) {
  pixelText(svg, 6, 9, 4, "BUDGET", C.ink2);
  px(svg, 6, 12, 46, 5, C.ink);
  px(svg, 7, 13, 44, 3, C.paper);
  px(svg, 7, 13, Math.round(44 * budget / 100), 3, C.orange);
  pixelText(svg, 6, 24, 4, budget + "%", C.ink);

  sprite(svg, SPRITES.kibble, W - 45, 6);
  pixelText(svg, W - 35, 11, 4, "x" + run.toolCallsDone, C.ink);
  const glyph = { running: "play", waiting: "pause", completed: "check", failed: "cross", interrupted: "stop", cancelled: "stop" }[state];
  sprite(svg, SPRITES[glyph], W - 12, 5);
}

function drawScene(run) {
  layout();
  const state = run.state;
  const budget = run.budgetUsed;
  const progress = run.progress;
  const remaining = Math.max(0, run.toolCalls - run.toolCallsDone);
  const key = [W, state, Math.round(progress), budget, run.toolCallsDone, remaining, !!run.reportFile].join("|");
  if (key === sceneKey) return; // redraw only on change, so animations do not restart
  sceneKey = key;

  const svg = $("scene");
  while (svg.lastChild && svg.lastChild.tagName !== "title") svg.removeChild(svg.lastChild);
  $("scene-title").textContent = run.job + ": " + STATE_LABEL[state] + ", " + Math.round(progress) + "% done";
  skyline(svg);
  hud(svg, run, state, budget);

  // the can (the report) at the far end
  const canRows = run.reportFile ? SPRITES.canOpen : SPRITES.can;
  const canX = W - 17;
  const canRoof = roofAt(canX + 5);
  sprite(svg, canRows, canX, canRoof - canRows.length);

  // the cat: its position is progress
  const pose = POSE[state];
  const rows = catRows(pose, run.weight);
  const cw = rows[0].length;
  const start = 4;
  const last = canX - cw - 4;
  let catX = Math.round(start + (last - start) * progress / 100);
  if (state === "completed" || state === "waiting") catX = last;
  if (roofAt(catX + cw / 2) === null) catX = ROOFS.find((r) => r.x > catX).x + 2; // never stand in a gap
  const roof = roofAt(catX + cw / 2);

  // kibble ahead = tool calls still to do
  const room = canX - 6 - (catX + cw + 4);
  const shown = Math.min(remaining, 6, Math.max(0, Math.floor(room / 11)));
  for (let i = 0; i < shown; i++) {
    const kx = catX + cw + 4 + i * 11;
    const kr = roofAt(kx + 4);
    if (kr !== null) sprite(svg, SPRITES.kibble, kx, kr - SPRITES.kibble.length);
  }

  const lift = pose === "leap" ? 12 : 0;
  sprite(svg, rows, catX, roof - rows.length - lift, pose === "leap" ? "bob" : null);
  if (state === "interrupted" || state === "cancelled") sprite(svg, SPRITES.zz, catX + cw - 4, roof - rows.length - 9, "drift");
}

// ------------------------------------------------------------------ list page

async function renderList() {
  const runs = await api("runs");
  const box = $("runs");
  box.replaceChildren();
  if (runs.length === 0) {
    const empty = h("div", "empty");
    empty.append(h("p", null, "No runs yet."),
      h("p", "meta", "Try purrsist demo for a one-minute crash and recovery, or read the guide."));
    box.append(empty);
    return;
  }
  runs.slice().reverse().forEach((run) => {
    const state = run.state;
    const card = h("button", "run-card");
    card.type = "button";
    card.append(catIcon(POSE[state], run.weight, STATE_LABEL[state]));
    const body = h("div");
    const row = h("div", "row");
    row.append(h("h3", null, run.job), h("span", "status " + (run.interrupted ? "INTERRUPTED" : run.status), STATE_LABEL[state]));
    body.append(row, h("p", "meta", run.runId), gauge(null, run.progress));
    card.append(body);
    card.addEventListener("click", () => { location.hash = run.runId; });
    box.append(card);
  });
}

function gauge(label, value, valueText, kind) {
  const g = h("div", kind ? "gauge " + kind : "gauge");
  if (label) g.append(h("span", "label", label));
  const track = h("div", "track");
  const fill = h("div", "fill");
  fill.style.width = pct(value) + "%";
  track.append(fill);
  g.append(track, h("span", "pct", valueText || pct(value) + "%"));
  return g;
}

// ------------------------------------------------------------------ detail page

async function renderDetail(runId) {
  const run = await api("runs/" + encodeURIComponent(runId));
  const state = run.state;
  const budget = run.budgetUsed;

  drawScene(run);
  $("d-title").textContent = run.job;
  $("d-goal").textContent = run.runId + " · " + run.goal;
  $("d-status").className = "status " + (run.interrupted ? "INTERRUPTED" : run.status);
  $("d-status").textContent = STATE_LABEL[state];

  // banner: the one thing to know right now
  const banner = $("d-banner");
  let text = "";
  const sdk = run.source === "sdk";
  if (state === "interrupted") text = sdk
    ? "Your script is not running. Run it again (same command): it continues from the log."
    : "No worker is running this run. Resume it below, or with: purrsist resume " + run.runId;
  else if (run.cancelRequested) text = "Cancel requested. The worker stops before its next step.";
  else if (state === "failed") text = "Failed: " + run.failReason;
  else if (state === "cancelled") text = "Cancelled: " + (run.cancelReason || "");
  else if (state === "completed") text = run.finalText || "Completed.";
  else if (run.resumes > 0 && sdk) text = "Picked up again " + run.resumes + " time" + (run.resumes === 1 ? "" : "s")
    + " after a crash or stop. Finished steps were replayed from the log, not redone.";
  else if (run.resumes > 0) text = "Picked up again " + run.resumes + " time" + (run.resumes === 1 ? "" : "s")
    + " after a crash or pause. " + run.reusedResults + " finished result" + (run.reusedResults === 1 ? " was" : "s were") + " reused, not redone.";
  banner.hidden = !text;
  banner.textContent = text;

  renderApprovals(run);
  renderActions(run, state);
  renderLegend(state, budget, run);
  renderGauges(run);
  renderKeywords(run);

  if (run.lastSeq !== detailSeq) {
    detailSeq = run.lastSeq;
    await Promise.all([renderResults(runId), renderReport(run)]);
  }
  await renderTimeline(runId);
}

function renderApprovals(run) {
  const box = $("d-approvals");
  box.replaceChildren();
  run.pendingApprovals.forEach((p) => {
    const card = h("div", "approval");
    card.append(h("h3", null, (p.repeat ? "Run it again? " : "Needs your approval: ") + p.tool.replace("__", ": ")));
    if (p.repeat) card.append(h("p", "question", p.question));
    Object.entries(p.args || {}).forEach(([name, value]) => {
      card.append(h("p", "arg-name", name));
      if (name === "markdown" && typeof value === "string") {
        // show the report as it will look once published, not as raw Markdown
        const preview = h("article", "report preview");
        preview.append(...markdown(value));
        card.append(preview);
      } else {
        card.append(h("pre", null, typeof value === "string" ? value : JSON.stringify(value, null, 2)));
      }
    });
    if (p.decided) {
      card.append(h("p", "meta", (p.decided === "approve" ? "Approved" : "Denied")
        + ". The worker continues on its next check; if none is running, press Resume."));
    } else {
      const buttons = h("div", "buttons");
      const deny = h("button", "btn", "Deny");
      const approve = h("button", "btn primary", "Approve");
      deny.addEventListener("click", () => post(run.runId, "approvals/" + encodeURIComponent(p.key) + "?decision=deny"));
      approve.addEventListener("click", () => post(run.runId, "approvals/" + encodeURIComponent(p.key) + "?decision=approve"));
      buttons.append(deny, approve);
      card.append(buttons);
    }
    box.append(card);
  });
}

function renderActions(run, state) {
  const box = $("d-actions");
  box.replaceChildren();
  if (run.resumable) {
    const resume = h("button", "btn primary", "Resume");
    resume.addEventListener("click", () => post(run.runId, "resume"));
    box.append(resume);
  }
  const finished = state === "completed" || state === "failed" || state === "cancelled";
  if (!finished && !run.cancelRequested) {
    const cancel = h("button", "btn", "Cancel run");
    cancel.addEventListener("click", () => {
      if (window.confirm("Cancel this run for good? Finished results stay on disk, but it will not continue.")) {
        post(run.runId, "cancel");
      }
    });
    box.append(cancel);
  }
}

function legendItem(svg, caption, on, off, tip, onClick) {
  const f = h("figure", (on ? "on" : off ? "off" : "") + (onClick ? " clickable" : ""));
  f.append(svg, h("figcaption", null, caption));
  if (tip) f.title = tip;
  if (onClick) {
    f.setAttribute("role", "button");
    f.tabIndex = 0;
    f.addEventListener("click", onClick);
    f.addEventListener("keydown", (e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); onClick(); } });
  }
  return f;
}

function jumpTo(id) {
  const el = $(id);
  if (el && !el.hidden) el.scrollIntoView({ behavior: "smooth", block: "start" });
}

function renderLegend(state, budget, run) {
  const sys = $("legend");
  sys.replaceChildren(
    legendItem(catIcon("leap", 1, "Running"), "Running", state === "running", false,
      "Running: the cat leaps across the roofs toward the can"),
    legendItem(catIcon("sit", 1, "Waiting"), "Waiting", state === "waiting", false,
      "Waiting: a step needs your approval before it can run"),
    legendItem(catIcon("sleep", 1, "Asleep"), "Asleep", state === "interrupted" || state === "cancelled", false,
      "Asleep: the worker stopped (crash, pause or cancel). Resume picks up where it left off"),
    legendItem(catIcon("fall", 1, "Failed"), "Failed", state === "failed", false,
      "Failed: the run ended with an error"),
  );

  const level = run.weight;
  const weights = $("weights");
  weights.replaceChildren();
  const tips = ["Light: under a third of the step and token budget used",
    "Normal: a third to two thirds of the budget used", "Heavy: over two thirds of the budget used"];
  ["Light", "Normal", "Heavy"].forEach((label, i) => {
    if (i > 0) weights.append(h("span", "arrow", "→"));
    weights.append(legendItem(catIcon("sit", i, label), label, i === level, i !== level, tips[i]));
  });

  const items = $("items");
  const kib = spriteIcon(SPRITES.kibble, "Tool calls");
  const tin = spriteIcon(run.reportFile ? SPRITES.canOpen : SPRITES.can, "Report");
  items.replaceChildren(
    legendItem(kib, "Calls " + run.toolCallsDone + "/" + run.toolCalls, false, false,
      "Tool calls finished / planned. Click to see them in the timeline", () => {
        $("timeline").classList.remove("collapsed");
        renderTimeline(currentRun);
        jumpTo("timeline-block");
      }),
    legendItem(tin, run.reportFile ? "Report out" : "No report yet", false, false,
      run.reportFile ? "The published report. Click to read it" : "The report appears here once published",
      run.reportFile ? () => jumpTo("report-block") : undefined),
  );
}

function renderGauges(run) {
  const b = run.budget || {};
  const steps = gauge("Steps " + run.steps + " / " + b.maxSteps, b.maxSteps ? (100 * run.steps) / b.maxSteps : 0, undefined, "budget");
  // An SDK run has no token budget and no known number of steps ahead, so only the step budget applies.
  if (run.source === "sdk") {
    $("gauges").replaceChildren(steps);
    return;
  }
  $("gauges").replaceChildren(
    steps,
    gauge("Tokens " + run.tokens.toLocaleString(), b.maxTokens ? (100 * run.tokens) / b.maxTokens : 0, undefined, "budget"),
    gauge("Progress", run.progress),
  );
}

function renderKeywords(run) {
  const words = run.source === "sdk" ? [
    run.active ? "Script running" : "Script not running",
    "Picked up " + run.resumes + "×",
    "Python SDK",
  ] : [
    run.active ? "Worker active" : "No worker",
    "Picked up " + run.resumes + "×",
    "Reused " + run.reusedResults,
    "Executions " + run.realExecutions,
    "LLM calls " + run.llmCalls,
    "Model: " + (b(run).provider || "?"),
  ];
  if (run.orphansStopped) words.push("Orphans stopped " + run.orphansStopped);
  if (run.cancelRequested) words.push("Cancel requested");
  $("keywords").replaceChildren(...words.map((w) => h("span", "pill", w)));
}

const b = (run) => run.budget || {};

async function renderResults(runId) {
  const data = await api("runs/" + encodeURIComponent(runId) + "/results");
  const block = $("results-block");
  const chart = $("chart");
  chart.replaceChildren();
  const metric = data.metric;
  const rows = data.rows.filter((r) => typeof (r.output || {})[metric] === "number");
  block.hidden = rows.length === 0 && data.failures.length === 0;
  if (block.hidden) return;

  rows.sort((a, z) => z.output[metric] - a.output[metric]);
  const values = rows.map((r) => r.output[metric]);
  const max = Math.max(...values);
  const min = Math.min(...values);
  const floor = min - (max - min || Math.abs(max) || 1) * 0.2;
  chart.append(h("p", "meta", "Ranked by " + metric + ". Bars are scaled from just below the lowest value, so small differences show."));
  rows.forEach((r, i) => {
    const row = h("div", "bar-row" + (i === 0 ? " best" : ""));
    const bar = h("div", "bar");
    const fill = h("span");
    fill.style.width = pct((100 * (r.output[metric] - floor)) / (max - floor)) + "%";
    bar.append(fill);
    row.append(h("span", "name", argsText(r.args) + (i === 0 ? "  ★" : "")), bar, h("span", "value", r.output[metric].toFixed(4)));
    chart.append(row);
  });
  data.failures.forEach((f) => {
    const row = h("div", "bar-row failed");
    row.title = f.reason || "failed";
    row.append(h("span", "name", argsText(f.args)), h("div", "bar"), h("span", "value", "failed"));
    chart.append(row);
  });
}

function argsText(args) {
  return Object.keys(args || {}).sort().map((k) => k + "=" + args[k]).join(" ");
}

async function renderReport(run) {
  const block = $("report-block");
  if (!run.reportFile) {
    block.hidden = true;
    return;
  }
  try {
    const report = await api("runs/" + encodeURIComponent(run.runId) + "/report");
    $("report").replaceChildren(...markdown(report.markdown));
    block.hidden = false;
  } catch (err) {
    block.hidden = false;
    $("report").replaceChildren(h("p", "meta", "Could not load the report: " + err.message));
  }
}

/** A deliberately small Markdown renderer that only ever creates text nodes. */
function markdown(text) {
  const out = [];
  const lines = text.split("\n");
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    if (/^#{1,3} /.test(line)) {
      out.push(inline(h("h" + Math.min(3, line.indexOf(" ")), null), line.replace(/^#+ /, "")));
      i++;
    } else if (line.trim().startsWith("|")) {
      const table = h("table");
      let header = true;
      while (i < lines.length && lines[i].trim().startsWith("|")) {
        const cells = lines[i].trim().replace(/^\||\|$/g, "").split("|").map((c) => c.trim());
        if (!cells.every((c) => /^:?-{3,}:?$/.test(c))) {
          const tr = h("tr");
          cells.forEach((c) => tr.append(inline(h(header ? "th" : "td"), c)));
          table.append(tr);
          header = false;
        }
        i++;
      }
      out.push(table);
    } else if (/^- /.test(line)) {
      const ul = h("ul");
      while (i < lines.length && /^- /.test(lines[i])) {
        ul.append(inline(h("li"), lines[i].slice(2)));
        i++;
      }
      out.push(ul);
    } else if (line.trim()) {
      out.push(inline(h("p"), line));
      i++;
    } else {
      i++;
    }
  }
  return out;
}

function inline(node, text) {
  for (const part of text.split(/(\*\*[^*]+\*\*|`[^`]+`)/)) {
    if (part.startsWith("**") && part.endsWith("**")) node.append(h("strong", null, part.slice(2, -2)));
    else if (part.startsWith("`") && part.endsWith("`") && part.length > 1) node.append(h("code", null, part.slice(1, -1)));
    else if (part) node.append(document.createTextNode(part));
  }
  return node;
}

const MARK = {
  OK: "✓", OK_EMPTY: "○", FAILED: "×", TIMED_OUT: "×", DENIED: "⊘",
  RUN_RESUMED: "↻", APPROVAL_REQUESTED: "?", APPROVAL_GRANTED: "✓", APPROVAL_DENIED: "⊘",
  RUN_COMPLETED: "■", RUN_FAILED: "×", RUN_CANCELLED: "□", RUN_STARTED: "▶",
  LLM_RESPONDED: "✦", TOOL_ATTEMPT_FAILED: "!",
};

async function renderTimeline(runId) {
  const events = await api("runs/" + encodeURIComponent(runId) + "/events?after=" + lastSeq);
  const list = $("timeline");
  events.forEach((e) => {
    const key = e.status || e.type;
    const bad = ["FAILED", "TIMED_OUT", "RUN_FAILED", "TOOL_ATTEMPT_FAILED"].includes(key);
    const li = h("li", bad ? "bad" : "");
    li.append(h("span", "mark", MARK[key] || "·"),
      h("span", "time", new Date(e.at).toLocaleTimeString([], { hour12: false })), h("span", null, e.text));
    list.prepend(li);
    lastSeq = Math.max(lastSeq, e.seq);
  });
  const count = list.children.length;
  const toggle = $("tl-toggle");
  toggle.hidden = count <= TIMELINE_SHOWN;
  toggle.textContent = list.classList.contains("collapsed") ? "Show all " + count + " events" : "Show fewer";
}

const TIMELINE_SHOWN = 30;

// ------------------------------------------------------------------ actions + routing

async function post(runId, path) {
  try {
    await api("runs/" + encodeURIComponent(runId) + "/" + path, { method: "POST" });
    notice("");
    refresh();
  } catch (err) {
    notice("Could not do that: " + err.message);
  }
}

/** "#guide" is the guide; "#<run-id>" is one run; no hash is the run list. */
function showRoute() {
  const hash = decodeURIComponent(location.hash.slice(1));
  const guide = hash === "guide";
  const runId = guide ? "" : hash;
  if (runId !== (currentRun || "")) {
    currentRun = runId || null;
    lastSeq = 0;
    detailSeq = -1;
    sceneKey = "";
    $("timeline").replaceChildren();
  }
  onGuide = guide;
  $("guide").hidden = !guide;
  $("list").hidden = guide || !!currentRun;
  $("detail").hidden = guide || !currentRun;
  $("nav-runs").classList.toggle("active", !guide);
  $("nav-guide").classList.toggle("active", guide);
  if (guide) remember(SEEN_GUIDE);
  window.scrollTo(0, 0);
}

async function refresh() {
  if (onGuide) return; // the guide is static
  try {
    if (currentRun) await renderDetail(currentRun);
    else await renderList();
    $("conn").textContent = "updated " + new Date().toLocaleTimeString();
    if (!$("notice").textContent.startsWith("Could not do")) notice("");
  } catch (err) {
    // Stale data must never look live: say so plainly.
    $("conn").textContent = "not updating";
    notice(err.status === 401
      ? "Open the full link printed by `purrsist serve` (it contains the access token)."
      : "Could not load data: " + err.message);
  }
}

$("back").addEventListener("click", () => { location.hash = ""; });
$("tl-toggle").addEventListener("click", () => {
  $("timeline").classList.toggle("collapsed");
  renderTimeline(currentRun);
});
window.addEventListener("resize", () => { sceneKey = ""; });
/** Fills every <svg data-sprite="name"> on the page (logo, guide pictures). */
function drawStaticSprites() {
  document.querySelectorAll("svg[data-sprite]").forEach((svg) => {
    const rows = SPRITES[svg.dataset.sprite];
    if (!rows) return;
    const w = Math.max(...rows.map((r) => r.length));
    svg.setAttribute("viewBox", `-1 -1 ${w + 2} ${rows.length + 2}`);
    svg.setAttribute("shape-rendering", "crispEdges");
    sprite(svg, rows, 0, 0);
  });
}

// ------------------------------------------------------------------ guide, welcome, commands

let onGuide = false;
const SEEN_GUIDE = "purrsist.seenGuide";

// Browser storage is only a convenience here: if it is blocked, the welcome box just shows again.
function remember(key) {
  try { localStorage.setItem(key, "1"); } catch (ignored) { /* storage unavailable */ }
}
function remembered(key) {
  try { return localStorage.getItem(key) === "1"; } catch (ignored) { return false; }
}

const COMMANDS = [
  ["Start and continue", [
    ["purrsist run <job.yaml>", "Start a new run of a job"],
    ["purrsist resume <run-id>", "Continue a run after a crash, pause or approval"],
    ["purrsist resume --all", "Continue every unfinished run"],
    ["purrsist demo", "Watch a run crash on purpose and recover (1 min)"],
    ["purrsist init my-sweep", "Start your own job: a job file and a script template"],
  ]],
  ["Look", [
    ["purrsist status", "Every run and its state"],
    ["purrsist trace <run-id>", "A readable timeline of one run"],
    ["purrsist watch <run-id>", "This dashboard, drawn in the terminal"],
    ["purrsist serve", "Open this dashboard (add --host 0.0.0.0 for a phone)"],
    ["purrsist tools <job.yaml>", "List the tools the job's MCP servers offer"],
  ]],
  ["Decide", [
    ["purrsist approve <run-id>", "Approve the step that is waiting"],
    ["purrsist approve <run-id> --deny", "Deny it instead"],
    ["purrsist cancel <run-id>", "Stop a run for good (finished results stay)"],
  ]],
  ["Test", [
    ["purrsist bench --trials 20", "Crash-test with random kill -9 and count duplicates"],
    ["purrsist bench --mcp --trials 20", "The same with an MCP tool in the loop"],
    ["purrsist bench --log", "Measure what saving each step to disk costs"],
  ]],
];

async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch (ignored) {
    // Clipboard access needs a secure page (localhost is fine; a LAN address is not).
    const area = h("textarea", "offscreen");
    area.value = text;
    document.body.append(area);
    area.select();
    let ok = false;
    try { ok = document.execCommand("copy"); } catch (ignoredToo) { ok = false; }
    area.remove();
    return ok;
  }
}

function renderCommands() {
  const box = $("command-list");
  if (box.childElementCount) return;
  COMMANDS.forEach(([group, rows]) => {
    box.append(h("p", "eyebrow", group));
    const list = h("div", "cmd-list");
    rows.forEach(([cmd, what]) => {
      const row = h("div", "cmd");
      const code = h("code", null, cmd);
      const btn = h("button", "btn small", "Copy");
      btn.type = "button";
      btn.addEventListener("click", async () => {
        btn.textContent = (await copyText(cmd)) ? "Copied" : "Select it";
        setTimeout(() => { btn.textContent = "Copy"; }, 1500);
      });
      row.append(h("div", "cmd-text"), btn);
      row.firstChild.append(code, h("p", "meta", what));
      list.append(row);
    });
    box.append(list);
  });
}

function openCommands() {
  renderCommands();
  $("commands").showModal();
}

async function start() {
  try {
    SPRITES = await (await fetch("/sprites.json")).json();
  } catch (err) {
    notice("Could not load the pixel art (sprites.json): " + err.message);
    return;
  }
  drawStaticSprites();
  $("open-commands").addEventListener("click", openCommands);
  $("guide-commands").addEventListener("click", openCommands);
  $("close-commands").addEventListener("click", () => $("commands").close());
  // A click on the dark backdrop (outside the box) closes it too.
  $("commands").addEventListener("click", (e) => { if (e.target === $("commands")) $("commands").close(); });
  $("welcome").hidden = remembered(SEEN_GUIDE);
  $("welcome-close").addEventListener("click", () => { remember(SEEN_GUIDE); $("welcome").hidden = true; });
  window.addEventListener("hashchange", () => { showRoute(); refresh(); });
  if (!token) notice("Open the full link printed by `purrsist serve` (it contains the access token).");
  showRoute();
  refresh();
  setInterval(refresh, 1500);
}

start();
