# SPDX-License-Identifier: Apache-2.0
"""The tools the example agents can use, as Purrsist steps. Shared by all examples.

Three kinds of step, one per kind of side effect:
  train          safe to repeat: a (simulated) training run; redoing it is only wasted time
  record_result  not safe to repeat, but the tracker honours idempotency keys
  publish_report not safe to repeat, and a person must approve it first
"""

from __future__ import annotations

import json
import math
import re
import time
from pathlib import Path
from typing import Any

import purrsist

GOAL = ("Find the learning rate with the best validation accuracy. Train with at least four learning "
        "rates between 0.0001 and 0.1 (seed 1), record every result, then publish a short Markdown report "
        "with a ranked table. Call one tool at a time.")

SYSTEM = ("You are a careful ML research assistant. Use only the tools given. If a tool returns an "
          "error, take it into account and carry on. When the report is published (or was refused), "
          "reply with a two-sentence summary and call no more tools.")

DATA = Path("lab-data")

# JSON Schema for each tool: the format both Gemini and OpenAI-style APIs accept.
TOOLS: list[dict[str, Any]] = [
    {"name": "train", "description": "Train the model once and return its validation accuracy.",
     "parameters": {"type": "object", "properties": {
         "lr": {"type": "number", "description": "learning rate"},
         "seed": {"type": "integer"}}, "required": ["lr", "seed"]}},
    {"name": "record_result", "description": "Save one training result in the experiment tracker.",
     "parameters": {"type": "object", "properties": {
         "lr": {"type": "number"}, "seed": {"type": "integer"}, "val_acc": {"type": "number"}},
         "required": ["lr", "seed", "val_acc"]}},
    {"name": "publish_report", "description": "Publish the final report. A person must approve it.",
     "parameters": {"type": "object", "properties": {
         "title": {"type": "string"}, "markdown": {"type": "string"}}, "required": ["title", "markdown"]}},
]


@purrsist.step()
def train(lr: float, seed: int) -> dict:
    time.sleep(1.0)  # stands in for minutes of GPU time
    if lr > 0.3:
        # Retrying a diverged run cannot help: Permanent tells Purrsist not to.
        raise purrsist.Permanent(f"loss became NaN at lr={lr}")
    peak = 1 - 0.04 * abs(math.log10(max(lr, 1e-9)) + 2.5)  # best near lr = 0.003
    return {"lr": lr, "seed": seed, "val_acc": round(max(0.1, peak - 0.003 * seed), 4)}


@purrsist.step(safe_to_repeat=False, honors_key=True)
def record_result(lr: float, seed: int, val_acc: float) -> dict:
    # A real tracker (W&B, MLflow, a database) would take the key as an idempotency key.
    # This file-based one does the same: a key it has seen is not added again.
    key = purrsist.step_key()
    tracker = DATA / "tracker.jsonl"
    tracker.parent.mkdir(exist_ok=True)
    seen = {json.loads(line)["key"] for line in tracker.read_text().splitlines()} if tracker.exists() else set()
    if key not in seen:
        with tracker.open("a") as f:
            f.write(json.dumps({"key": key, "lr": lr, "seed": seed, "val_acc": val_acc}) + "\n")
    return {"recorded": True}


@purrsist.step(safe_to_repeat=False, needs_approval=True)
def publish_report(title: str, markdown: str) -> dict:
    slug = re.sub(r"[^a-z0-9]+", "-", title.lower()).strip("-")[:60] or "report"
    path = Path("reports") / f"{slug}.md"
    path.parent.mkdir(exist_ok=True)
    path.write_text(f"# {title}\n\n{markdown}\n")
    return {"published": str(path)}


_BY_NAME = {"train": train, "record_result": record_result, "publish_report": publish_report}


def call(name: str, args: dict[str, Any]) -> dict[str, Any]:
    """Runs the tool the model asked for. Every problem becomes a result the model can read."""
    tool = _BY_NAME.get(name)
    if tool is None:
        return {"error": f"no tool named {name!r}"}
    try:
        return tool(**args)
    except TypeError as e:  # wrong or missing arguments from the model
        return {"error": f"bad arguments for {name}: {e}"}
    except purrsist.Denied:
        return {"error": "a person refused this; do not try again"}
    except purrsist.StepFailed as e:
        return {"error": f"{e.error_type}: {e.message}"}
