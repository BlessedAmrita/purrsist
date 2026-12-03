# SPDX-License-Identifier: Apache-2.0
"""The agent loop the SDK crash benchmark kills (see crash_bench.py).

    python agent_app.py OUT_DIR            with Purrsist
    python agent_app.py OUT_DIR --naive    the same loop, decorators turned into no-ops

The "model" is a fixed plan with a short delay, so every trial does the same work and
costs nothing. Every side effect is appended (fsynced) to OUT_DIR, outside the run
folder, so the benchmark can count what really happened.
"""

from __future__ import annotations

import json
import os
import sys
import time
import uuid
from collections.abc import Callable
from pathlib import Path
from typing import Any

OUT = Path(sys.argv[1])
NAIVE = "--naive" in sys.argv
LRS = [0.0001, 0.001, 0.003, 0.01, 0.1]
PLAN: list[tuple[str, Any]] = [a for lr in LRS for a in (("train", lr), ("record", lr))] + [("publish", None),
                                                                                        ("finish", None)]

if NAIVE:
    def _identity(*_: Any, **__: Any) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
        return lambda fn: fn
    step, workflow = _identity, _identity

    def idempotency_key() -> str:
        return uuid.uuid4().hex  # what a loop without durable step ids typically sends
else:
    import purrsist
    step, workflow, idempotency_key = purrsist.step, purrsist.workflow, purrsist.step_key


def effect(name: str, value: Any) -> None:
    with open(OUT / f"{name}.jsonl", "a") as f:
        f.write(json.dumps(value) + "\n")
        f.flush()
        os.fsync(f.fileno())


@step()
def ask_model(history: list) -> dict:
    effect("llm", len(history))
    time.sleep(0.05)  # model latency
    kind, lr = PLAN[len(history)]
    return {"tool": kind, "lr": lr}


@step()
def train(lr: float) -> dict:
    effect("train", lr)
    time.sleep(0.1)
    return {"lr": lr, "val_acc": round(1 - abs(lr - 0.003), 4)}


@step(safe_to_repeat=False, honors_key=True)
def record(lr: float, val_acc: float) -> str:
    key = idempotency_key()
    seen = OUT / "tracker-keys.jsonl"
    keys = set(seen.read_text().splitlines()) if seen.exists() else set()
    if json.dumps(key) not in keys:  # the tracker ignores a key it has already seen
        effect("tracker", {"lr": lr, "val_acc": val_acc})
        effect("tracker-keys", key)
    return "recorded"


@step(safe_to_repeat=False)
def publish(rows: list) -> str:
    effect("publish", rows)
    return "published"


@workflow("bench-agent")
def main(goal: str) -> str:
    history: list = []
    results: list = []
    while True:
        action = ask_model(history)
        if action["tool"] == "finish":
            return "done"
        if action["tool"] == "train":
            result: Any = train(action["lr"])
            results.append(result)
        elif action["tool"] == "record":
            result = record(action["lr"], next(r["val_acc"] for r in results if r["lr"] == action["lr"]))
        else:
            result = publish(results)
        history.append(result)


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    print(main("find the best learning rate"))
