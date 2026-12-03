# SPDX-License-Identifier: Apache-2.0
"""Real crashes: the app kills itself with SIGKILL at each crash point
(PURRSIST_CRASH_AT), is run again, and every side effect must have happened once."""

from __future__ import annotations

import json
import os
import signal
import subprocess
import sys
from pathlib import Path

import pytest

from purrsist import _control, _paths, _state, _wal

APP = Path(__file__).with_name("crash_app.py")
N = 3  # crash_app.LRS
# How often each event happens in one clean run of crash_app: 3x(ask_model, train) + publish.
POINTS = ([f"TOOL_INTENT:{i}" for i in range(1, 8)] + [f"TOOL_EXEC:{i}" for i in range(1, 8)]
          + [f"TOOL_RESULT:{i}" for i in range(1, 8)] + [f"TOOL_STARTED:{i}" for i in range(1, 5)]
          + ["RUN_STARTED:1", "RUN_COMPLETED:1"])


def run_app(tmp: Path, crash_at: str | None = None) -> subprocess.CompletedProcess[str]:
    env = {k: v for k, v in os.environ.items() if not k.startswith("PURRSIST_")}
    env["PURRSIST_RUNS_DIR"] = str(tmp / "runs")
    if crash_at:
        env["PURRSIST_CRASH_AT"] = crash_at
    return subprocess.run([sys.executable, str(APP), str(tmp / "out")], cwd=tmp, env=env,
                          capture_output=True, text=True, timeout=60)


def lines(tmp: Path, name: str) -> list:
    path = tmp / "out" / f"{name}.jsonl"
    return [json.loads(x) for x in path.read_text().splitlines()] if path.exists() else []


def deny_uncertain_publish(tmp: Path) -> bool:
    """A person answers "run it again?" with no, before the rerun. True if it was asked."""
    runs = tmp / "runs"
    for run_id in _paths.list_run_ids(runs):
        paths = _paths.RunPaths(runs, run_id)
        state = _state.fold(_wal.read_only(paths.wal))
        for s in state.steps:
            if s.uncertain and s.tool.endswith("publish"):
                _control.record_decision(paths.approvals, f"{s.key}~repeat{s.started}", False, "test")
                return True
    return False


def final_state(tmp: Path) -> _state.RunState:
    ids = _paths.list_run_ids(tmp / "runs")
    assert len(ids) == 1, "a crash must never start a second run"
    return _state.fold(_wal.read_only(_paths.RunPaths(tmp / "runs", ids[0]).wal))


def assert_exactly_once(tmp: Path, publishes: int = 1) -> None:
    tracker = lines(tmp, "tracker")
    assert sorted(e["lr"] for e in tracker) == sorted([0.1, 0.01, 0.001])
    assert len({e["key"] for e in tracker}) == N
    assert len(lines(tmp, "publish")) == publishes
    llm = lines(tmp, "llm")
    assert sorted(set(llm)) == list(range(N))
    assert len(llm) <= N + 1, "only a call in flight at the crash may run again"


@pytest.mark.parametrize("point", POINTS)
def test_crash_at_each_point_then_resume(tmp_path: Path, point: str) -> None:
    (tmp_path / "out").mkdir()
    first = run_app(tmp_path, point)
    assert first.returncode == -signal.SIGKILL, first.stderr
    if point == "RUN_COMPLETED:1":
        # Killed after the run was durably completed: running the script again returns
        # the recorded result and repeats nothing.
        again = run_app(tmp_path)
        assert again.returncode == 0, again.stderr
        assert again.stdout.strip() == "published" and "already completed" in again.stderr
        assert final_state(tmp_path).status == "COMPLETED"
        assert_exactly_once(tmp_path)
        return
    asked = deny_uncertain_publish(tmp_path)
    second = run_app(tmp_path)
    state = final_state(tmp_path)
    if asked:
        # The log cannot tell whether publish ran before the kill; the person said no.
        # Killed at TOOL_STARTED it had not run yet, at TOOL_EXEC it had: never twice.
        assert second.returncode != 0 and "Denied" in second.stderr
        assert state.status == "FAILED"
        assert_exactly_once(tmp_path, publishes=0 if point.startswith("TOOL_STARTED") else 1)
    else:
        assert second.returncode == 0, second.stderr
        assert second.stdout.strip() == "published"
        assert state.status == "COMPLETED"
        assert_exactly_once(tmp_path)


def test_crash_after_every_single_result(tmp_path: Path) -> None:
    """Each process records one result and dies; the run still finishes, nothing doubled."""
    (tmp_path / "out").mkdir()
    for _ in range(20):
        done = run_app(tmp_path, "TOOL_RESULT:1")
        if done.returncode == 0:
            break
        assert done.returncode == -signal.SIGKILL, done.stderr
    assert final_state(tmp_path).status == "COMPLETED"
    assert_exactly_once(tmp_path)
    assert lines(tmp_path, "llm") == list(range(N))


def test_crash_while_resuming(tmp_path: Path) -> None:
    (tmp_path / "out").mkdir()
    # TOOL_EXEC events: ask_model 1, train 2, ask_model 3, train 4: die after the 2nd train ran.
    assert run_app(tmp_path, "TOOL_EXEC:4").returncode == -signal.SIGKILL
    assert run_app(tmp_path, "RUN_RESUMED:1").returncode == -signal.SIGKILL
    assert run_app(tmp_path).returncode == 0
    assert_exactly_once(tmp_path)
    assert len(lines(tmp_path, "train_attempts")) == N + 1, "the uncertain train ran again with the same key"
