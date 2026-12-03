# SPDX-License-Identifier: Apache-2.0
"""Where a run's files live. Mirrors RunPaths.java; the rules are in docs/LOG_FORMAT.md."""

from __future__ import annotations

import os
import re
import secrets
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

# Run ids become folder names; without this check "../../etc" could escape the runs dir.
_SAFE_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,80}")


def runs_dir() -> Path:
    configured = os.environ.get("PURRSIST_RUNS_DIR", "").strip()
    return Path(configured) if configured else Path("runs")


def new_run_id() -> str:
    return f"run-{datetime.now():%Y%m%d-%H%M%S}-{secrets.token_hex(2)}"


def check_run_id(run_id: str) -> str:
    if not _SAFE_ID.fullmatch(run_id) or ".." in run_id:
        raise ValueError(f"Invalid run id {run_id!r}: use letters, digits, '.', '_' or '-' (max 81 chars)")
    return run_id


@dataclass(frozen=True)
class RunPaths:
    runs: Path
    run_id: str

    def __post_init__(self) -> None:
        check_run_id(self.run_id)

    @property
    def run_dir(self) -> Path:
        return self.runs / self.run_id

    @property
    def wal(self) -> Path:
        return self.run_dir / "steps.wal"

    @property
    def approvals(self) -> Path:
        return self.run_dir / "approvals.jsonl"

    @property
    def control(self) -> Path:
        return self.run_dir / "control.jsonl"

    @property
    def lock(self) -> Path:
        return self.run_dir / "run.lock"


def list_run_ids(runs: Path) -> list[str]:
    """Folders holding a steps.wal, sorted by name (which sorts by start time for new ids)."""
    if not runs.is_dir():
        return []
    return sorted(d.name for d in runs.iterdir() if (d / "steps.wal").is_file())
