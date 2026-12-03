# SPDX-License-Identifier: Apache-2.0
from pathlib import Path

import pytest

from purrsist import _jsonl
from purrsist._wal import CorruptLogError


def test_append_and_read(tmp_path: Path) -> None:
    path = tmp_path / "approvals.jsonl"
    _jsonl.append(path, {"key": "a", "decision": "approve"})
    _jsonl.append(path, {"key": "b", "decision": "deny"})
    assert [v["key"] for v in _jsonl.read_all(path)] == ["a", "b"]
    assert path.read_text().count("\n") == 2


def test_torn_tail_is_ignored_then_repaired_on_append(tmp_path: Path) -> None:
    path = tmp_path / "control.jsonl"
    _jsonl.append(path, {"n": 1})
    with path.open("ab") as f:
        f.write(b'{"n": 2, "tor')
    assert _jsonl.read_all(path) == [{"n": 1}]
    _jsonl.append(path, {"n": 3})
    assert _jsonl.read_all(path) == [{"n": 1}, {"n": 3}]


def test_unreadable_complete_line_is_corruption(tmp_path: Path) -> None:
    path = tmp_path / "approvals.jsonl"
    path.write_text('{"n":1}\nnot json\n{"n":2}\n')
    with pytest.raises(CorruptLogError):
        _jsonl.read_all(path)


def test_missing_file_reads_empty(tmp_path: Path) -> None:
    assert _jsonl.read_all(tmp_path / "nope.jsonl") == []
