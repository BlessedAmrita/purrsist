# SPDX-License-Identifier: Apache-2.0
import zlib
from pathlib import Path

import pytest

from purrsist import _wal
from purrsist._wal import CorruptLogError, Record, StepLog


def write_three(path: Path) -> None:
    with StepLog.open_for_write(path) as log:
        for i in range(3):
            log.append("TOOL_INTENT", {"i": i})


def test_line_format_is_crc_space_compact_json(tmp_path: Path) -> None:
    path = tmp_path / "steps.wal"
    with StepLog.open_for_write(path) as log:
        log.append("RUN_STARTED", {"runId": "r", "text": "héllo"})
    line = path.read_bytes()
    assert line.endswith(b"\n") and line.count(b"\n") == 1
    crc, body = line[:8], line[9:-1]
    assert line[8:9] == b" "
    assert crc == b"%08x" % zlib.crc32(body)
    assert body.startswith(b'{"v":1,"seq":1,"type":"RUN_STARTED","at":')
    assert "héllo".encode() in body


def test_round_trip_and_reopen_continues_sequence(tmp_path: Path) -> None:
    path = tmp_path / "steps.wal"
    write_three(path)
    with StepLog.open_for_write(path) as log:
        assert log.append("TOOL_RESULT", {}).seq == 4
    records = _wal.read_only(path)
    assert [r.seq for r in records] == [1, 2, 3, 4]
    assert records[1].data == {"i": 1}


def test_torn_last_line_is_ignored_by_readers_and_cut_by_writer(tmp_path: Path) -> None:
    path = tmp_path / "steps.wal"
    write_three(path)
    good = path.read_bytes()
    path.write_bytes(good + b'1234abcd {"v":1,"se')
    assert len(_wal.read_only(path)) == 3
    assert path.read_bytes() != good  # the reader left the file alone
    with StepLog.open_for_write(path) as log:
        assert len(log.records) == 3
        log.append("TOOL_RESULT", {})
    assert [r.seq for r in _wal.read_only(path)] == [1, 2, 3, 4]


def test_bad_checksum_on_last_complete_line_is_a_torn_tail(tmp_path: Path) -> None:
    path = tmp_path / "steps.wal"
    write_three(path)
    data = bytearray(path.read_bytes())
    data[-3] ^= 0x01  # flip a bit inside the last record's JSON
    path.write_bytes(bytes(data))
    assert len(_wal.read_only(path)) == 2


def test_damage_in_the_middle_is_corruption(tmp_path: Path) -> None:
    path = tmp_path / "steps.wal"
    write_three(path)
    lines = path.read_bytes().split(b"\n")
    lines[1] = lines[1].replace(b'"i":1', b'"i":7')
    path.write_bytes(b"\n".join(lines))
    with pytest.raises(CorruptLogError, match="followed by valid"):
        _wal.read_only(path)
    with pytest.raises(CorruptLogError):
        StepLog.open_for_write(path)


def test_sequence_gap_is_corruption(tmp_path: Path) -> None:
    path = tmp_path / "steps.wal"
    path.write_bytes(_wal.encode(Record(1, "RUN_STARTED", 0, {})) + _wal.encode(Record(3, "RUN_RESUMED", 0, {})))
    with pytest.raises(CorruptLogError, match="Sequence gap"):
        _wal.read_only(path)


@pytest.mark.parametrize("body", [
    b'{"v":2,"seq":1,"type":"RUN_STARTED","at":0,"data":{}}',
    b'{"v":1,"seq":1,"type":"NOT_A_TYPE","at":0,"data":{}}',
    b'{"v":1,"seq":1,"type":"RUN_STARTED","at":0,"data":[]}',
    b'{"v":1,"seq":1,"type":"RUN_STARTED","at":0,"data":{"x":NaN}}',
    b'[1,2,3]',
])
def test_checksum_valid_but_invalid_record_counts_as_bad_line(tmp_path: Path, body: bytes) -> None:
    path = tmp_path / "steps.wal"
    path.write_bytes(b"%08x " % zlib.crc32(body) + body + b"\n")
    assert _wal.read_only(path) == []


def test_uppercase_crc_is_accepted(tmp_path: Path) -> None:
    body = b'{"v":1,"seq":1,"type":"RUN_STARTED","at":0,"data":{}}'
    path = tmp_path / "steps.wal"
    path.write_bytes(b"%08X " % zlib.crc32(body) + body + b"\n")
    assert len(_wal.read_only(path)) == 1


def test_append_refuses_nan_and_unknown_types(tmp_path: Path) -> None:
    with StepLog.open_for_write(tmp_path / "steps.wal") as log:
        with pytest.raises(ValueError):
            log.append("RUN_STARTED", {"x": float("nan")})
        with pytest.raises(ValueError):
            log.append("NOPE", {})
        assert log.records == []


def test_create_is_atomic_and_leaves_no_temp_file(tmp_path: Path) -> None:
    path = tmp_path / "run" / "steps.wal"
    path.parent.mkdir()
    _wal.create(path, {"runId": "run"})
    assert [r.type for r in _wal.read_only(path)] == ["RUN_STARTED"]
    assert not (path.parent / "steps.wal.creating").exists()
