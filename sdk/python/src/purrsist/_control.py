# SPDX-License-Identifier: Apache-2.0
"""People's decisions and requests: approvals.jsonl and control.jsonl.

Mirrors Approvals.java and Control.java. These files exist because the log has one
writer: people (dashboard, CLIs) write here, and the run copies what it reads into
its own log.
"""

from __future__ import annotations

import time
from pathlib import Path
from typing import Any

from . import _jsonl


def _now_ms() -> int:
    return time.time_ns() // 1_000_000


def find_decision(approvals: Path, key: str) -> bool | None:
    """True for approve, False for deny, None if nobody has decided. The first decision wins."""
    for line in _jsonl.read_all(approvals):
        if line.get("key") == key:
            return line.get("decision") == "approve"
    return None


def record_decision(approvals: Path, key: str, approve: bool, by: str) -> None:
    _jsonl.append(approvals, {"key": key, "decision": "approve" if approve else "deny", "by": by, "at": _now_ms()})


def request_cancel(control: Path, by: str, reason: str | None) -> None:
    _jsonl.append(control, {"action": "cancel", "by": by,
                            "reason": reason.strip() if reason and reason.strip() else "Cancelled by a person",
                            "at": _now_ms()})


def cancel_request(control: Path) -> dict[str, Any] | None:
    """The first cancel request, if any."""
    for line in _jsonl.read_all(control):
        if line.get("action") == "cancel":
            return line
    return None
