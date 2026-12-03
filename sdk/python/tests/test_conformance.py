# SPDX-License-Identifier: Apache-2.0
"""Both runtimes read and write the same run folder (docs/LOG_FORMAT.md).

Runs the real purrsist.jar. Without it these tests are skipped, unless
PURRSIST_REQUIRE_JAR=1 (set in CI) turns a missing jar into a failure.
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

import pytest

from purrsist import _jsonl, _paths, _wal, cli
from purrsist._lock import RunActiveError, RunLock, is_held
from purrsist._view import summarize
from purrsist._wal import StepLog

REPO = Path(__file__).resolve().parents[3]
JAR = Path(os.environ.get("PURRSIST_JAR", REPO / "target" / "purrsist.jar"))

if not JAR.is_file():
    if os.environ.get("PURRSIST_REQUIRE_JAR") == "1":
        raise RuntimeError(f"PURRSIST_REQUIRE_JAR=1 but {JAR} does not exist; run mvn package first")
    pytest.skip(f"{JAR} not built (mvn package)", allow_module_level=True)


def java(*args: str, runs: Path | None = None, env: dict[str, str] | None = None) -> str:
    cmd = ["java", "-jar", str(JAR), *args] + (["--runs-dir", str(runs)] if runs else [])
    done = subprocess.run(cmd, capture_output=True, text=True, timeout=120, env=env)
    assert done.returncode == 0, done.stderr
    return done.stdout


def write_sdk_run(runs: Path, run_id: str) -> _paths.RunPaths:
    paths = _paths.RunPaths(runs, run_id)
    with RunLock.acquire(paths.lock):
        _wal.create(paths.wal, {
            "runId": run_id, "source": "sdk", "workflow": "lr-sweep",
            "inputs": {"args": ["find the best learning rate"], "kwargs": {}},
            "budgets": {"maxSteps": 50}, "baseDir": str(runs),
            "sdk": {"lang": "python", "version": "0.1.0", "entry": "agent.py"},
        })
        with StepLog.open_for_write(paths.wal) as log:
            key0, key1 = f"{run_id}:0:0", f"{run_id}:1:0"
            log.append("TOOL_INTENT", {"key": key0, "step": 0, "index": 0, "tool": "ask_model",
                                       "args": {"prompt": "héllo"}, "argsSha256": "0" * 64,
                                       "argsTruncated": False, "flags": {}})
            log.append("TOOL_RESULT", {"key": key0, "status": "OK", "output": {"lr": 0.01}, "reused": False})
            log.append("TOOL_INTENT", {"key": key1, "step": 1, "index": 0, "tool": "publish",
                                       "args": {"report": "r"}, "argsSha256": "1" * 64,
                                       "argsTruncated": False, "flags": {}})
            log.append("APPROVAL_REQUESTED", {"key": key1, "tool": "publish", "args": {"report": "r"}})
    return paths


def status_line(out: str, run_id: str) -> str:
    return next(line for line in out.splitlines() if line.startswith(run_id))


def test_record_types_match_the_java_enum() -> None:
    source = (REPO / "src/main/java/dev/amritap/purrsist/internal/log/RecordType.java").read_text()
    body = source[source.index("enum RecordType {"):]
    body = re.sub(r"/\*.*?\*/", "", body, flags=re.S)
    assert set(re.findall(r"\b([A-Z][A-Z_]+)\b", body)) == _wal.RECORD_TYPES


def test_java_reads_a_python_written_run(tmp_path: Path) -> None:
    paths = write_sdk_run(tmp_path, "run-py-1")
    line = status_line(java("status", runs=tmp_path), "run-py-1")
    assert "WAITING_APPROVAL" in line and "1/2" in line and "lr-sweep" in line
    trace = java("trace", "run-py-1", runs=tmp_path)
    assert "Run started: lr-sweep (python)" in trace
    assert "Waiting for approval: publish" in trace
    # Java's approve writes approvals.jsonl; Python reads the decision back.
    java("approve", "run-py-1", runs=tmp_path)
    assert _jsonl.read_all(paths.approvals)[0]["key"] == "run-py-1:1:0"
    assert _jsonl.read_all(paths.approvals)[0]["decision"] == "approve"


def test_java_sees_a_python_held_lock_and_the_shared_runs_dir_variable(tmp_path: Path) -> None:
    paths = write_sdk_run(tmp_path, "run-py-2")
    env = {**os.environ, "PURRSIST_RUNS_DIR": str(tmp_path)}
    with RunLock.acquire(paths.lock):
        assert "WAITING_APPROVAL*" in status_line(java("status", env=env), "run-py-2")
    assert "WAITING_APPROVAL*" not in status_line(java("status", env=env), "run-py-2")


def test_java_refuses_to_resume_a_python_run(tmp_path: Path) -> None:
    write_sdk_run(tmp_path, "run-py-3")
    done = subprocess.run(["java", "-jar", str(JAR), "resume", "run-py-3", "--runs-dir", str(tmp_path)],
                          capture_output=True, text=True, timeout=60)
    assert done.returncode != 0
    assert "running your script again" in done.stderr
    assert "purrsist resume" not in done.stderr


def test_python_reads_a_java_written_run_and_approves_it(tmp_path: Path) -> None:
    job_dir = tmp_path / "job"
    shutil.copytree(REPO / "examples" / "sweep", job_dir)
    runs = tmp_path / "runs"
    paths = _paths.RunPaths(runs, "run-java-1")
    worker = subprocess.Popen(
        ["java", "-jar", str(JAR), "run", str(job_dir / "toy-sweep.yaml"),
         "--run-id", paths.run_id, "--runs-dir", str(runs)],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        request = None
        deadline = time.monotonic() + 120
        while request is None:
            assert worker.poll() is None, worker.communicate()
            assert time.monotonic() < deadline, "Java run never asked for approval"
            request = next((r for r in _wal.read_only(paths.wal) if r.type == "APPROVAL_REQUESTED"), None)
            time.sleep(0.2)

        # The Java worker holds run.lock while it waits; Python must see that.
        assert is_held(paths.lock)
        with pytest.raises(RunActiveError):
            RunLock.acquire(paths.lock, wait_seconds=0.2)

        waiting = summarize(paths)
        assert (waiting.source, waiting.name, waiting.status) == ("job", "toy-lr-sweep", "WAITING_APPROVAL")
        assert waiting.pending[0].approval_key == request.data["key"]
        assert cli.main(["--runs-dir", str(runs), "approve", paths.run_id]) == 0
        out, err = worker.communicate(timeout=120)
        assert worker.returncode == 0, err
    finally:
        if worker.poll() is None:
            worker.kill()

    records = _wal.read_only(paths.wal)
    assert [r.seq for r in records] == list(range(1, len(records) + 1))
    assert records[0].type == "RUN_STARTED" and records[-1].type == "RUN_COMPLETED"
    assert any(r.type == "APPROVAL_GRANTED" for r in records)
    trace = java("trace", paths.run_id, runs=runs).strip().splitlines()
    assert len(trace) == len(records)
    assert not is_held(paths.lock)



SDK_APP = """
import purrsist

@purrsist.step()
def plan(goal: str) -> dict:
    return {"lr": 0.01}

@purrsist.step(safe_to_repeat=False, needs_approval=True)
def publish(report: dict) -> str:
    return "published"

@purrsist.workflow("interop")
def main(goal: str) -> str:
    return publish(plan(goal))

print(main("check both languages"))
"""


def test_java_approves_a_waiting_python_workflow(tmp_path: Path) -> None:
    runs = tmp_path / "runs"
    env = {k: v for k, v in os.environ.items() if not k.startswith("PURRSIST_")}
    env["PURRSIST_RUNS_DIR"] = str(runs)
    script = subprocess.Popen([sys.executable, "-c", SDK_APP], cwd=tmp_path, env=env,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        deadline = time.monotonic() + 60
        while True:
            assert script.poll() is None, script.communicate()
            assert time.monotonic() < deadline, "the script never asked for approval"
            ids = _paths.list_run_ids(runs)
            if ids and summarize(_paths.RunPaths(runs, ids[0])).pending:
                break
            time.sleep(0.1)
        run_id = ids[0]
        line = status_line(java("status", runs=runs), run_id)
        assert "WAITING_APPROVAL*" in line and "interop" in line
        java("approve", run_id, runs=runs)
        out, err = script.communicate(timeout=60)
        assert script.returncode == 0, err
        assert out.strip() == "published"
    finally:
        if script.poll() is None:
            script.kill()
    assert "COMPLETED" in status_line(java("status", runs=runs), run_id)
    trace = java("trace", run_id, runs=runs)
    assert "Run started: interop (python)" in trace and "Approved: publish" in trace and "Run completed" in trace
