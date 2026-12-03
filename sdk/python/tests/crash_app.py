# SPDX-License-Identifier: Apache-2.0
"""A small agent loop for the crash tests (not a test itself).

Every side effect is appended, fsynced, to files in the folder given as argv[1],
outside the run folder, so the test can count what really happened.
"""

from __future__ import annotations

import json
import os
import sys
from pathlib import Path

import purrsist

OUT = Path(sys.argv[1])
LRS = [0.1, 0.01, 0.001]


def effect(name: str, value: object) -> None:
    with open(OUT / f"{name}.jsonl", "a") as f:
        f.write(json.dumps(value) + "\n")
        f.flush()
        os.fsync(f.fileno())


def effects(name: str) -> list:
    path = OUT / f"{name}.jsonl"
    return [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []


@purrsist.step()
def ask_model(i: int) -> dict:
    effect("llm", i)
    return {"lr": LRS[i]}


@purrsist.step(safe_to_repeat=False, honors_key=True)
def train(lr: float) -> dict:
    # A tracker that honours idempotency keys: a repeated key is not applied twice.
    key = purrsist.step_key()
    effect("train_attempts", key)
    if key not in {e["key"] for e in effects("tracker")}:
        effect("tracker", {"key": key, "lr": lr})
    return {"lr": lr, "acc": 1 - lr}


@purrsist.step(safe_to_repeat=False)
def publish(report: list) -> str:
    effect("publish", report)
    return "published"


@purrsist.workflow("crash-app")
def main(n: int) -> str:
    results = [train(ask_model(i)["lr"]) for i in range(n)]
    return publish(results)


if __name__ == "__main__":
    print(main(len(LRS)))
