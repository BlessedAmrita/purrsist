# SPDX-License-Identifier: Apache-2.0
"""One workflow run: finding or creating it, and moving each step forward durably.

Like AgentRuntime.java, nothing important lives only in memory: every decision is
appended to the log first, and the in-memory state is just the fold of that log. So
a fresh start and a resume after kill -9 take the same path.

The ordering rule for every step (docs/LOG_FORMAT.md):
  TOOL_INTENT -> approval (if needed) -> TOOL_STARTED (if not safe to repeat)
  -> run the function -> TOOL_RESULT
"""

from __future__ import annotations

import asyncio
import os
import shlex
import sys
import time
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Any

from . import _control, _json, _jsoncheck, _paths, _wal
from ._crash import CrashPoints
from ._errors import (BudgetExceeded, Cancelled, Denied, InputsChanged, NotAnSdkRun, Permanent, StepFailed,
                      WorkflowChanged)
from ._lock import RunLock
from ._state import FINAL, RunState, StepState, fold
from ._version import __version__
from ._wal import CorruptLogError, StepLog

APPROVAL_POLL_SECONDS = 1.0
# Tests replace these to skip real waiting; every pause goes through them.
sleep = time.sleep
async_sleep = asyncio.sleep


def backoff_seconds(attempt: int) -> float:
    """1s, 2s, 4s, ... capped at 30s, before retry number `attempt`."""
    return min(30.0, 2.0 ** (attempt - 1))


def _say(message: str) -> None:
    # stderr, not logging: these lines ask a person to act (approve, rerun), so they
    # must show even when the application never configured logging.
    print(f"[purrsist] {message}", file=sys.stderr, flush=True)


def _rerun_command() -> str:
    return "PURRSIST_FRESH=1 python " + shlex.join(sys.argv)


def _short(value: Any, limit: int = 200) -> str:
    text = _json.dumps(value)
    return text if len(text) <= limit else text[: limit - 3] + "..."


@dataclass(frozen=True)
class StepSpec:
    name: str
    safe_to_repeat: bool
    needs_approval: bool
    honors_key: bool
    retries: int

    def flags(self) -> dict[str, bool]:
        return {"safeToRepeat": self.safe_to_repeat, "honorsKey": self.honors_key,
                "needsApproval": self.needs_approval}


@dataclass(frozen=True)
class Wait:
    seconds: float


@dataclass(frozen=True)
class Execute:
    pass


@dataclass(frozen=True)
class Done:
    value: Any = None
    error: BaseException | None = None

    def unwrap(self) -> Any:
        if self.error is not None:
            raise self.error
        return self.value


Action = Wait | Execute | Done


def _first_record(wal: Path) -> _wal.Record:
    with wal.open("rb") as f:
        records, _ = _wal.scan(f.readline())
    if not records:
        # Creation is atomic (steps.wal.creating + rename), so this is damage, not a crash.
        raise CorruptLogError(f"{wal} has no valid first record", 0)
    return records[0]


def _run_name(started: dict[str, Any]) -> str:
    if started.get("source") == "sdk":
        return str(started.get("workflow", ""))
    job = started.get("job")
    return str(job.get("name", "")) if isinstance(job, dict) else ""


@dataclass(frozen=True)
class Completed:
    """A finished run with the same name and inputs: its recorded result is the answer."""
    run_id: str
    at: int
    output: Any


def _scan(runs: Path, name: str, inputs: dict[str, Any]) -> tuple[_paths.RunPaths | None, Completed | None]:
    """The newest unfinished run with this name (SDK or not: a Java run with the same
    name is reported and refused, not passed over), and the result of the newest
    finished SDK run with the same inputs, if that run completed.

    Like a DBOS workflow ID, (name, inputs) identifies the work: calling it again after
    it completed returns the recorded result instead of repeating every side effect.
    """
    unfinished: tuple[int, str] | None = None
    latest: tuple[int, str, _wal.Record] | None = None
    for run_id in _paths.list_run_ids(runs):
        paths = _paths.RunPaths(runs, run_id)
        first = _first_record(paths.wal)
        if _run_name(first.data) != name:
            continue
        records = _wal.read_only(paths.wal)
        # Only the final record type is needed, so this works for Java runs as well.
        final = next((r for r in reversed(records) if r.type in FINAL), None)
        if final is None:
            if unfinished is None or (first.at, run_id) > unfinished:
                unfinished = (first.at, run_id)
        elif first.data.get("source") == "sdk" and first.data.get("inputs") == inputs:
            if latest is None or (first.at, run_id) > latest[:2]:
                latest = (first.at, run_id, final)
    completed = None
    if latest is not None and latest[2].type == "RUN_COMPLETED":
        completed = Completed(latest[1], latest[2].at, latest[2].data.get("output"))
    return (None if unfinished is None else _paths.RunPaths(runs, unfinished[1])), completed


class Run:
    def __init__(self, paths: _paths.RunPaths, lock: RunLock, log: StepLog, name: str) -> None:
        self.paths = paths
        self._lock = lock
        self._log = log
        self.name = name
        self.state: RunState = fold(log.records)
        self.crash = CrashPoints.from_environment()
        self.cursor = 0  # how many steps this process's workflow has called so far
        self._busy: str | None = None

    # ------------------------------------------------------------ opening

    @classmethod
    def open(cls, name: str, inputs: dict[str, Any], max_steps: int) -> Run | Completed:
        """Resumes the newest unfinished run, returns an identical completed one, or starts one."""
        runs = _paths.runs_dir()
        if os.environ.get("PURRSIST_FRESH", "").strip() == "1":
            return cls._create(runs, name, inputs, max_steps)
        while True:
            paths, completed = _scan(runs, name, inputs)
            if paths is None:
                if completed is None:
                    return cls._create(runs, name, inputs, max_steps)
                when = datetime.fromtimestamp(completed.at / 1000).strftime("%Y-%m-%d %H:%M:%S")
                _say(f"workflow '{name}' already completed at {when} (run {completed.run_id}) with these inputs; "
                     f"returning its recorded result. Set PURRSIST_FRESH=1 to run again.")
                return completed
            run = cls._resume(paths, name, inputs)
            if run is not None:
                return run
            # It finished between our look and taking its lock: look again.

    @classmethod
    def _create(cls, runs: Path, name: str, inputs: dict[str, Any], max_steps: int) -> Run:
        paths = _paths.RunPaths(runs, _paths.new_run_id())
        while paths.run_dir.exists():
            paths = _paths.RunPaths(runs, _paths.new_run_id())
        paths.run_dir.mkdir(parents=True)
        lock = RunLock.acquire(paths.lock)
        try:
            _wal.create(paths.wal, {
                "runId": paths.run_id, "source": "sdk", "workflow": name, "inputs": inputs,
                "budgets": {"maxSteps": max_steps}, "baseDir": os.getcwd(),
                "sdk": {"lang": "python", "version": __version__, "entry": os.path.basename(sys.argv[0])},
            })
            run = cls(paths, lock, StepLog.open_for_write(paths.wal), name)
        except BaseException:
            lock.close()
            raise
        run.crash.at("RUN_STARTED")
        _say(f"started run {paths.run_id} ({name}) in {runs}")
        return run

    @classmethod
    def _resume(cls, paths: _paths.RunPaths, name: str, inputs: dict[str, Any]) -> Run | None:
        # Checked before locking or reading further: a run's source never changes, and a Java
        # run's log is neither the SDK's to fold nor to write.
        if _first_record(paths.wal).data.get("source") != "sdk":
            raise NotAnSdkRun(
                f"The newest unfinished run named '{name}' in {paths.runs} is {paths.run_id}, a job.yaml run "
                f"of the Java runtime. The Python SDK cannot continue it. Continue it with "
                f"`purrsist resume {paths.run_id}`, stop it with `purrsist cancel {paths.run_id}`, "
                f"or give your workflow a different name.")
        lock = RunLock.acquire(paths.lock)
        try:
            log = StepLog.open_for_write(paths.wal)
        except BaseException:
            lock.close()
            raise
        run = cls(paths, lock, log, name)
        try:
            if run.state.finished:
                run.close()
                return None
            request = _control.cancel_request(paths.control)
            if request is not None:
                # A person cancelled it while nothing was running it. Record that now, so the
                # cancelled run never blocks new calls (with other inputs, say).
                reason = str(request.get("reason", "Cancelled by a person"))
                run.append("RUN_CANCELLED", {"reason": reason, "by": str(request.get("by", ""))})
                run.close()
                _say(f"run {paths.run_id} was cancelled ({reason}); not resuming it")
                return None
            started = run.state.started
            if started.get("inputs") != inputs:
                raise InputsChanged(
                    f"Workflow '{name}' has an unfinished run {paths.run_id} started with inputs "
                    f"{_short(started.get('inputs'))}, but was called with {_short(inputs)}. "
                    f"Call it with the same inputs to continue that run, or start a fresh run with: "
                    f"{_rerun_command()}")
            run.append("RUN_RESUMED", {"afterSeq": run.state.last_seq, "orphansStopped": 0})
        except BaseException:
            run.close()
            raise
        _say(f"resuming run {paths.run_id} ({name}): {len(run.state.steps)} step(s) recorded")
        return run

    def close(self) -> None:
        try:
            self._log.close()
        finally:
            self._lock.close()

    # ------------------------------------------------------------ log

    def append(self, kind: str, data: dict[str, Any]) -> None:
        self.state.apply(self._log.append(kind, data))
        self.crash.at(kind)

    def _check_cancel(self) -> None:
        request = _control.cancel_request(self.paths.control)
        if request is not None:
            reason = str(request.get("reason", "Cancelled by a person"))
            self.append("RUN_CANCELLED", {"reason": reason, "by": str(request.get("by", ""))})
            raise Cancelled(reason)

    def _flush_raised(self) -> None:
        """The workflow moved past a failed step, so its failure is now part of history."""
        if self.cursor > 0:
            prev = self.state.steps[self.cursor - 1]
            if prev.needs_flush():
                raised = prev.pending_raise or {}
                self.append("TOOL_RESULT", {"key": prev.key, "status": "FAILED", "output": None,
                                            "reason": raised.get("reason", ""),
                                            "errorType": raised.get("errorType", ""),
                                            "permanent": False, "reused": False})

    # ------------------------------------------------------------ steps

    def begin_step(self, spec: StepSpec, args: dict[str, Any]) -> StepCall:
        if self._busy is not None:
            raise RuntimeError(
                f"Step '{spec.name}' was called while step '{self._busy}' is still running. Purrsist runs one "
                f"step at a time per workflow (no asyncio.gather or threads over steps): call them one after another.")
        self._check_cancel()
        self._flush_raised()
        n = self.cursor
        sha = _jsoncheck.fingerprint(args)
        if n < len(self.state.steps):
            recorded = self.state.steps[n]
            if recorded.tool != spec.name or recorded.args_sha != sha:
                what = (f"was '{recorded.tool}' but is now '{spec.name}'" if recorded.tool != spec.name
                        else f"('{spec.name}') was called with different arguments")
                raise WorkflowChanged(
                    f"Run {self.paths.run_id} cannot be resumed: step #{n} {what}. The workflow code (or something "
                    f"it reads) changed since this run was recorded. Code between steps must be deterministic: "
                    f"anything random, time-based or I/O must happen inside a step. To start over, run: "
                    f"{_rerun_command()}")
        else:
            max_steps = int(self.state.started.get("budgets", {}).get("maxSteps", 0))
            if n >= max_steps:
                reason = f"Step budget used up (max_steps={max_steps})"
                self.append("RUN_FAILED", {"reason": reason})
                raise BudgetExceeded(reason)
            logged, truncated = _jsoncheck.for_log(args)
            self.append("TOOL_INTENT", {"key": f"{self.paths.run_id}:{n}:0", "step": n, "index": 0,
                                        "tool": spec.name, "args": logged, "argsSha256": sha,
                                        "argsTruncated": truncated, "flags": spec.flags()})
        self.cursor += 1
        self._busy = spec.name
        return StepCall(self, spec, self.state.steps[n], args)

    def end_step(self) -> None:
        self._busy = None

    # ------------------------------------------------------------ workflow end

    def complete(self, result: Any) -> Any:
        output = _jsoncheck.to_json(result, f"The return value of workflow '{self.name}'")
        self._flush_raised()
        if self.cursor != len(self.state.steps):
            raise WorkflowChanged(
                f"Run {self.paths.run_id}: the workflow returned after {self.cursor} step(s), but the log recorded "
                f"{len(self.state.steps)}. The workflow code changed since this run was recorded. Code between steps "
                f"must be deterministic. To start over, run: {_rerun_command()}")
        self.append("RUN_COMPLETED", {"text": output if isinstance(output, str) else _json.dumps(output),
                                      "output": output})
        return output

    def failed(self, error: BaseException) -> None:
        """The workflow raised. Only a refusal ends the run: rerunning would just replay it.
        Anything else (a bug, Ctrl+C) leaves the run resumable once the cause is fixed."""
        if isinstance(error, Denied) and not self.state.finished:
            self.append("RUN_FAILED", {"reason": f"Approval denied for step '{error.step}': {error.message}"})


def _type_name(error: BaseException) -> str:
    cls = type(error)
    return cls.__qualname__ if cls.__module__ == "builtins" else f"{cls.__module__}.{cls.__qualname__}"


def _replayed(spec: StepSpec, result: dict[str, Any]) -> Done:
    status = result.get("status")
    if status == "OK":
        return Done(value=result.get("output"))
    reason = str(result.get("reason", ""))
    if status == "DENIED":
        return Done(error=Denied(spec.name, reason))
    return Done(error=StepFailed(spec.name, str(result.get("errorType", "")), reason,
                                 bool(result.get("permanent", False))))


class StepCall:
    """One step call, driven by its wrapper: next() says what to do, and the wrapper
    reports back with succeeded()/failed(). Sync and async steps share this logic and
    differ only in how they sleep and call the function."""

    def __init__(self, run: Run, spec: StepSpec, step: StepState, args: dict[str, Any]) -> None:
        self._run = run
        self._spec = spec
        self._step = step
        self._args = args
        self._outcome: Done | None = None
        self._pause: float | None = None
        self._announced: str | None = None

    @property
    def key(self) -> str:
        return self._step.key

    def next(self) -> Action:
        run, spec, s = self._run, self._spec, self._step
        while True:
            if self._outcome is not None:
                return self._outcome
            if self._pause is not None:
                pause, self._pause = self._pause, None
                return Wait(pause)
            if s.result is not None:
                return _replayed(spec, s.result)
            if spec.needs_approval:
                if not s.approval_requested:
                    run.append("APPROVAL_REQUESTED", {"key": s.key, "tool": spec.name, "args": self._logged_args()})
                    continue
                if s.approved is None:
                    if self._await(s.key, repeat=False):
                        continue
                    return Wait(APPROVAL_POLL_SECONDS)
                if not s.approved:
                    run.append("TOOL_RESULT", {"key": s.key, "status": "DENIED", "output": None,
                                               "reason": "A person denied this action", "reused": False})
                    continue
            # A crash left it unclear whether this call ran, and the call cannot dedupe itself.
            if s.uncertain and not spec.safe_to_repeat and not spec.honors_key:
                if not s.repeat_requested:
                    run.append("APPROVAL_REQUESTED", {"key": s.key, "tool": spec.name, "args": self._logged_args(),
                                                      "repeat": True, "approvalKey": f"{s.key}~repeat{s.started}"})
                    continue
                if s.repeat_approved is None:
                    if self._await(s.repeat_key or "", repeat=True):
                        continue
                    return Wait(APPROVAL_POLL_SECONDS)
                # A grant clears "uncertain", so only a refusal gets here.
                run.append("TOOL_RESULT", {"key": s.key, "status": "DENIED", "output": None, "reused": False,
                                           "reason": "This call may already have run before a crash; "
                                                     "a person chose not to run it again"})
                continue
            if not spec.safe_to_repeat:
                run.append("TOOL_STARTED", {"key": s.key, "attempt": s.round_failures + 1})
            return Execute()

    def _logged_args(self) -> Any:
        return _jsoncheck.for_log(self._args)[0]

    def _await(self, approval_key: str, repeat: bool) -> bool:
        """Copies a person's decision into the log. False if there is none yet."""
        decision = _control.find_decision(self._run.paths.approvals, approval_key)
        if decision is None:
            self._run._check_cancel()
            if self._announced != approval_key:
                self._announced = approval_key
                question = "may already have run before a crash; run it again?" if repeat else "needs approval."
                _say(f"step '{self._spec.name}' {question} Waiting. Decide in the dashboard (purrsist serve) or "
                     f"with: python -m purrsist approve {self._run.paths.run_id}  (or deny)")
            return False
        data: dict[str, Any] = {"key": self._step.key}
        if repeat:
            data["repeat"] = True
        self._run.append("APPROVAL_GRANTED" if decision else "APPROVAL_DENIED", data)
        return True

    def succeeded(self, value: Any) -> None:
        self._run.crash.at("TOOL_EXEC")
        # If this raises, nothing is recorded: like a crash, the step will be redone (or,
        # if not safe to repeat, a person is asked) after the step is fixed.
        output = _jsoncheck.to_json(value, f"The return value of step '{self._spec.name}'")
        self._run.append("TOOL_RESULT", {"key": self._step.key, "status": "OK", "output": output, "reused": False})
        self._outcome = Done(value=output)

    def failed(self, error: Exception) -> None:
        self._run.crash.at("TOOL_EXEC")
        s, spec = self._step, self._spec
        error_type = _type_name(error)
        message = str(error) or error_type
        attempt = s.round_failures + 1
        if isinstance(error, Permanent):
            self._run.append("TOOL_RESULT", {"key": s.key, "status": "FAILED", "output": None, "reason": message,
                                             "errorType": error_type, "permanent": True, "reused": False})
            failure = StepFailed(spec.name, error_type, message, permanent=True)
        else:
            data = {"key": s.key, "attempt": attempt, "status": "FAILED", "reason": message, "errorType": error_type}
            if attempt <= spec.retries:
                self._run.append("TOOL_ATTEMPT_FAILED", data)
                self._pause = backoff_seconds(attempt)
                return
            self._run.append("TOOL_ATTEMPT_FAILED", {**data, "raised": True})
            failure = StepFailed(spec.name, error_type, message, permanent=False)
        failure.__cause__ = error
        self._outcome = Done(error=failure)
