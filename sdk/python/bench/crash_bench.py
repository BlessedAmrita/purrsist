# SPDX-License-Identifier: Apache-2.0
"""SDK crash benchmark: the same agent loop with and without Purrsist, each killed with
SIGKILL at a random moment and then run again until it finishes.

    python crash_bench.py --trials 100 --seed 1 > results.md

Counted outside the run folder: duplicate side effects (tracker rows, publishes),
missing ones, extra model calls and extra training runs. When Purrsist asks "this call
may already have run; run it again?", the benchmark answers no, like a person who cannot
check; those cases are counted too.
"""

from __future__ import annotations

import argparse
import json
import os
import platform
import random
import statistics
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path

from purrsist import _control, _paths
from purrsist._view import summarize

APP = Path(__file__).with_name("agent_app.py")
EXPECTED = {"llm": 12, "train": 5, "tracker": 5, "publish": 1}


@dataclass
class Totals:
    trials: int = 0
    killed: int = 0
    exact: int = 0
    dup_tracker: int = 0
    dup_publish: int = 0
    missing: int = 0
    extra_llm: int = 0
    extra_train: int = 0
    asked: int = 0
    restarts: list[int] = field(default_factory=list)


def lines(out: Path, name: str) -> int:
    path = out / f"{name}.jsonl"
    return len(path.read_text().splitlines()) if path.exists() else 0


def start(work: Path, naive: bool) -> subprocess.Popen[bytes]:
    env = {k: v for k, v in os.environ.items() if not k.startswith("PURRSIST_")}
    env["PURRSIST_RUNS_DIR"] = str(work / "runs")
    args = [sys.executable, str(APP), str(work / "out")] + (["--naive"] if naive else [])
    return subprocess.Popen(args, cwd=work, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def answer_no_if_asked(work: Path) -> bool:
    runs = work / "runs"
    for run_id in _paths.list_run_ids(runs):
        paths = _paths.RunPaths(runs, run_id)
        for q in summarize(paths).pending:
            if q.decided is None:
                _control.record_decision(paths.approvals, q.approval_key, False, "bench")
                return True
    return False


def run_to_end(work: Path, naive: bool, totals: Totals) -> int:
    """Runs the app until it exits 0. Returns how many processes that took."""
    for attempt in range(1, 6):
        proc = start(work, naive)
        while proc.poll() is None:
            if not naive and answer_no_if_asked(work):
                totals.asked += 1
            time.sleep(0.02)
        if proc.returncode == 0:
            return attempt
        # A "no" to "run it again?" ends a Purrsist run with Denied: that is a finished run.
        if not naive and any(summarize(_paths.RunPaths(work / "runs", r)).finished
                             for r in _paths.list_run_ids(work / "runs")):
            return attempt
    raise RuntimeError(f"app did not finish in {work}")


def baseline_seconds(naive: bool, runs: int = 3) -> float:
    times = []
    for _ in range(runs):
        with tempfile.TemporaryDirectory() as tmp:
            began = time.monotonic()
            assert start(Path(tmp), naive).wait() == 0
            times.append(time.monotonic() - began)
    return statistics.median(times)


def trial(naive: bool, kill_after: float, totals: Totals) -> None:
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        proc = start(work, naive)
        try:
            proc.wait(timeout=kill_after)
        except subprocess.TimeoutExpired:
            proc.kill()  # SIGKILL: no cleanup, like a power cut
            proc.wait()
            totals.killed += 1
        if proc.returncode != 0:
            totals.restarts.append(run_to_end(work, naive, totals))
        out = work / "out"
        counts = {name: lines(out, name) for name in EXPECTED}
        tracked = {json.loads(x)["lr"] for x in (out / "tracker.jsonl").read_text().splitlines()} \
            if (out / "tracker.jsonl").exists() else set()
        totals.trials += 1
        totals.dup_tracker += max(0, counts["tracker"] - len(tracked))
        totals.dup_publish += max(0, counts["publish"] - 1)
        totals.missing += (5 - len(tracked)) + (1 if counts["publish"] == 0 else 0)
        totals.extra_llm += counts["llm"] - EXPECTED["llm"]
        totals.extra_train += counts["train"] - EXPECTED["train"]
        totals.exact += counts["tracker"] == 5 and len(tracked) == 5 and counts["publish"] == 1


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--trials", type=int, default=100)
    parser.add_argument("--seed", type=int, default=1)
    args = parser.parse_args()
    rng = random.Random(args.seed)
    rows = []
    for naive in (False, True):
        base = baseline_seconds(naive)
        totals = Totals()
        for _ in range(args.trials):
            trial(naive, rng.uniform(0.0, base), totals)
        rows.append(("Without Purrsist" if naive else "With Purrsist", base, totals))
        print(f"done: {rows[-1][0]}", file=sys.stderr)

    print(f"{args.trials} trials per loop, seed {args.seed}: one SIGKILL at a random moment within a normal run, "
          f"then the same command again until it finishes.\n")
    print("| | " + " | ".join(name for name, _, _ in rows) + " |")
    print("|---|" + "---|" * len(rows))
    metrics = [
        ("Runs killed (the rest finished before the kill)", lambda t: f"{t.killed}"),
        ("Every side effect exactly once", lambda t: f"{t.exact} of {t.trials}"),
        ("Duplicate tracker rows", lambda t: f"{t.dup_tracker}"),
        ("Duplicate publishes", lambda t: f"{t.dup_publish}"),
        ("Missing side effects", lambda t: f"{t.missing}"),
        ("Extra model calls (per kill)", lambda t: f"{t.extra_llm} ({t.extra_llm / max(1, t.killed):.2f})"),
        ("Extra training runs (per kill)", lambda t: f"{t.extra_train} ({t.extra_train / max(1, t.killed):.2f})"),
        ('"Run it again?" questions (answered no)', lambda t: f"{t.asked}"),
    ]
    for label, fmt in metrics:
        print(f"| {label} | " + " | ".join(fmt(t) for _, _, t in rows) + " |")
    print(f"| Clean run time (median of 3) | " + " | ".join(f"{b:.2f} s" for _, b, _ in rows) + " |")
    print(f"\nMachine: {platform.system()} {platform.release()}, Python {platform.python_version()}, "
          f"{os.cpu_count()} CPUs.")


if __name__ == "__main__":
    main()
