# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

from pathlib import Path

import pytest

from purrsist import _paths, _runtime, _wal


class Runs:
    """The runs folder of one test, with helpers to look inside it."""

    def __init__(self, root: Path) -> None:
        self.root = root

    def ids(self) -> list[str]:
        return _paths.list_run_ids(self.root)

    def paths(self, run_id: str | None = None) -> _paths.RunPaths:
        ids = self.ids()
        return _paths.RunPaths(self.root, run_id or ids[-1])

    def records(self, run_id: str | None = None) -> list[_wal.Record]:
        return _wal.read_only(self.paths(run_id).wal)

    def types(self, run_id: str | None = None) -> list[str]:
        return [r.type for r in self.records(run_id)]


@pytest.fixture
def runs(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Runs:
    root = tmp_path / "runs"
    monkeypatch.setenv("PURRSIST_RUNS_DIR", str(root))
    monkeypatch.delenv("PURRSIST_FRESH", raising=False)
    monkeypatch.delenv("PURRSIST_CRASH_AT", raising=False)
    monkeypatch.chdir(tmp_path)
    monkeypatch.setattr(_runtime, "sleep", lambda s: None)
    monkeypatch.setattr(_runtime, "APPROVAL_POLL_SECONDS", 0.01)

    async def no_wait(seconds: float) -> None:
        return None
    monkeypatch.setattr(_runtime, "async_sleep", no_wait)
    return Runs(root)
