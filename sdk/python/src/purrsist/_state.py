# SPDX-License-Identifier: Apache-2.0
"""An SDK run's state, rebuilt from its log records. Mirrors RunState.java for SDK runs.

Pure: same records in, same state out. That is what makes "resume after a crash" and
"start fresh" the same code path.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

from ._errors import LogInconsistent
from ._wal import Record

FINAL = {"RUN_COMPLETED": "COMPLETED", "RUN_FAILED": "FAILED", "RUN_CANCELLED": "CANCELLED"}


@dataclass
class StepState:
    key: str
    number: int
    tool: str
    args_sha: str
    approval_requested: bool = False
    approved: bool | None = None
    started: int = 0
    uncertain: bool = False  # started, and the log does not say how it ended
    repeat_requested: bool = False
    repeat_key: str | None = None
    repeat_approved: bool | None = None
    round_failures: int = 0  # failed attempts since the step last ran out of retries
    pending_raise: dict[str, Any] | None = None  # out of retries, handed to the workflow, no result yet
    result: dict[str, Any] | None = None  # the TOOL_RESULT data

    def needs_flush(self) -> bool:
        return self.result is None and self.pending_raise is not None


@dataclass
class RunState:
    started: dict[str, Any] = field(default_factory=dict)
    steps: list[StepState] = field(default_factory=list)
    status: str = "RUNNING"
    last_seq: int = 0

    @property
    def finished(self) -> bool:
        return self.status != "RUNNING"

    def apply(self, r: Record) -> None:
        d = r.data
        self.last_seq = r.seq
        if r.type == "RUN_STARTED":
            self.started = d
        elif r.type == "TOOL_INTENT":
            if d.get("step") != len(self.steps):
                raise _inconsistent(r, f"TOOL_INTENT for step {d.get('step')}, expected {len(self.steps)}")
            self.steps.append(StepState(d["key"], d["step"], d["tool"], d.get("argsSha256", "")))
        elif r.type in FINAL:
            self.status = FINAL[r.type]
        elif r.type in ("TOOL_STARTED", "APPROVAL_REQUESTED", "APPROVAL_GRANTED", "APPROVAL_DENIED",
                        "TOOL_ATTEMPT_FAILED", "TOOL_RESULT"):
            self._apply_to_step(self._step(r), r)
        # RUN_RESUMED carries nothing the SDK needs; LLM_* never appear in SDK runs.

    @staticmethod
    def _apply_to_step(s: StepState, r: Record) -> None:
        d = r.data
        s.pending_raise = None  # any later record for the step means it was picked up again
        if r.type == "TOOL_STARTED":
            s.started += 1
            s.uncertain = True
            s.repeat_requested = False
            s.repeat_approved = None
        elif r.type == "APPROVAL_REQUESTED":
            if d.get("repeat"):
                s.repeat_requested = True
                s.repeat_key = d.get("approvalKey")
            else:
                s.approval_requested = True
        elif r.type in ("APPROVAL_GRANTED", "APPROVAL_DENIED"):
            granted = r.type == "APPROVAL_GRANTED"
            if d.get("repeat"):
                s.repeat_approved = granted
                if granted:
                    s.uncertain = False  # a person accepted the risk of running it again
            else:
                s.approved = granted
        elif r.type == "TOOL_ATTEMPT_FAILED":
            s.uncertain = False
            if d.get("raised"):
                s.round_failures = 0
                s.pending_raise = d
            else:
                s.round_failures += 1
        else:  # TOOL_RESULT
            s.uncertain = False
            s.result = d

    def _step(self, r: Record) -> StepState:
        key = r.data.get("key")
        for s in reversed(self.steps):
            if s.key == key:
                return s
        raise _inconsistent(r, f"record refers to unknown step {key}")


def _inconsistent(r: Record, message: str) -> LogInconsistent:
    return LogInconsistent(f"Log is inconsistent at record {r.seq}: {message}")


def fold(records: list[Record]) -> RunState:
    state = RunState()
    for r in records:
        state.apply(r)
    return state
