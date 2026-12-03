# SPDX-License-Identifier: Apache-2.0
"""Read-only summaries of any run, SDK or job.yaml, for the Python CLI.

Only the record types every runtime shares are used here (see docs/LOG_FORMAT.md),
so a person without Java can still see, approve and cancel a Java run.
Never writes the log: safe while the run's own process is appending to it.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

from . import _control, _wal
from ._lock import is_held
from ._paths import RunPaths
from ._state import FINAL

REPEAT_QUESTION = "may already have run before a crash; run it again?"


@dataclass
class Pending:
    approval_key: str
    step_key: str
    tool: str
    args: Any
    repeat: bool
    decided: bool | None = None  # a person decided, the run has not copied it into its log yet


@dataclass
class Step:
    key: str
    tool: str
    args: Any
    status: str = "RUNNING"  # the TOOL_RESULT status once there is one


@dataclass
class Summary:
    run_id: str
    name: str
    source: str
    status: str
    active: bool
    started_at: int
    updated_at: int
    detail: str  # final text, failure or cancel reason
    inputs: Any
    steps: list[Step] = field(default_factory=list)
    pending: list[Pending] = field(default_factory=list)
    cancel_requested: bool = False

    @property
    def finished(self) -> bool:
        return self.status in FINAL.values()

    @property
    def interrupted(self) -> bool:
        return not self.active and not self.finished

    @property
    def done(self) -> int:
        return sum(1 for s in self.steps if s.status != "RUNNING")


def _open_questions(records: list[_wal.Record]) -> list[Pending]:
    questions: dict[str, Pending] = {}
    for r in records:
        d = r.data
        if r.type == "APPROVAL_REQUESTED":
            repeat = bool(d.get("repeat"))
            key = str(d.get("approvalKey") if repeat else d.get("key"))
            questions[key] = Pending(key, str(d.get("key")), str(d.get("tool", "")), d.get("args"), repeat)
        elif r.type in ("APPROVAL_GRANTED", "APPROVAL_DENIED"):
            for key, q in list(questions.items()):
                if q.step_key == d.get("key") and q.repeat == bool(d.get("repeat")):
                    del questions[key]
        elif r.type == "TOOL_RESULT":
            for key, q in list(questions.items()):
                if q.step_key == d.get("key"):
                    del questions[key]
    return list(questions.values())


def summarize(paths: RunPaths) -> Summary:
    records = _wal.read_only(paths.wal)
    started = records[0].data if records else {}
    sdk = started.get("source") == "sdk"
    job = started.get("job") if isinstance(started.get("job"), dict) else {}
    status, detail = "RUNNING", ""
    steps: dict[str, Step] = {}
    for r in records:
        if r.type == "TOOL_INTENT":
            steps[r.data["key"]] = Step(r.data["key"], str(r.data.get("tool", "")), r.data.get("args"))
        elif r.type == "TOOL_RESULT" and r.data.get("key") in steps:
            steps[r.data["key"]].status = str(r.data.get("status", ""))
        elif r.type in FINAL:
            status = FINAL[r.type]
            detail = str(r.data.get("text") or r.data.get("reason") or "")
    pending = [] if status in FINAL.values() else _open_questions(records)
    for q in pending:
        q.decided = _control.find_decision(paths.approvals, q.approval_key)
    if pending:
        status = "WAITING_APPROVAL"
    return Summary(
        run_id=paths.run_id,
        name=str(started.get("workflow") if sdk else job.get("name", "")),
        source="sdk" if sdk else "job",
        status=status,
        active=is_held(paths.lock),
        started_at=records[0].at if records else 0,
        updated_at=records[-1].at if records else 0,
        detail=detail,
        inputs=started.get("inputs") if sdk else job.get("goal"),
        steps=list(steps.values()),
        pending=pending,
        cancel_requested=status not in FINAL.values() and _control.cancel_request(paths.control) is not None,
    )
