# SPDX-License-Identifier: Apache-2.0
"""Try Purrsist in 30 seconds: no API key, no setup.

    python crash_demo.py      # it kills itself (kill -9) at a random step
    python crash_demo.py      # run it again: it continues where it died

A fixed plan stands in for the model, so the only thing to watch is recovery:
finished steps are not run again, and nothing is recorded or published twice.
"""

from __future__ import annotations

import os
import random
from pathlib import Path

import lab_tools
import purrsist

PLAN = [0.0001, 0.001, 0.003, 0.01, 0.1]


@purrsist.step(safe_to_repeat=False)
def save_report(markdown: str) -> str:
    # Like lab_tools.publish_report, minus the approval, so the demo never waits for you.
    path = Path("reports") / "crash-demo.md"
    path.parent.mkdir(exist_ok=True)
    path.write_text(markdown)
    return str(path)


@purrsist.workflow("crash-demo")
def main(plan: list[float]) -> str:
    results = []
    for lr in plan:
        result = lab_tools.train(lr, 1)
        lab_tools.record_result(lr, 1, result["val_acc"])
        results.append(result)
    best = max(results, key=lambda r: r["val_acc"])
    table = "\n".join(f"| {r['lr']} | {r['val_acc']} |" for r in sorted(results, key=lambda r: -r["val_acc"]))
    save_report(f"# Crash demo\n\nBest lr: {best['lr']}\n\n| lr | val_acc |\n|---|---|\n{table}\n")
    return f"best lr {best['lr']} (val_acc {best['val_acc']})"


def arm_random_crash(marker: Path) -> None:
    """The first time in this folder only (delete ./runs to see it again): die right after a
    random step ran but before its result was saved, the most dangerous moment. Uses the
    SDK's own test hook, PURRSIST_CRASH_AT."""
    if marker.exists():
        return
    marker.parent.mkdir(parents=True, exist_ok=True)
    marker.write_text("crashed once\n")
    step = random.randint(1, 2 * len(PLAN) - 1)  # any train or record step, not the publish
    os.environ["PURRSIST_CRASH_AT"] = f"TOOL_EXEC:{step}"
    print(f"This run will kill itself (SIGKILL) after step {step} of {2 * len(PLAN) + 1}.", flush=True)


if __name__ == "__main__":
    runs = Path(os.environ.get("PURRSIST_RUNS_DIR", "").strip() or "runs")
    marker = runs / "crash-demo.crashed"
    arm_random_crash(marker)
    answer = main(PLAN)
    tracker = lab_tools.DATA / "tracker.jsonl"
    rows = tracker.read_text().splitlines() if tracker.exists() else []
    print(f"\nDone: {answer}.")
    print(f"Tracker rows: {len(rows)} for {len(PLAN)} learning rates (never doubled).")
    print("Look at it: python -m purrsist list   (or purrsist serve for the dashboard)")
