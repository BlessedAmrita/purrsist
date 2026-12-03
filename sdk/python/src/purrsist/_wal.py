# SPDX-License-Identifier: Apache-2.0
"""The write-ahead log, steps.wal. Mirrors StepLog.java; the format is docs/LOG_FORMAT.md.

Three promises, the same as the Java side:
 1. append() returns only after the record is fsynced to disk.
 2. A torn LAST line (crash mid-write) is cut off; everything before it is kept.
 3. Damage anywhere else raises CorruptLogError, never silently skipped.
"""

from __future__ import annotations

import os
import threading
import time
import zlib
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from . import _fs, _json

VERSION = 1

# Must equal the RecordType enum in Java; a conformance test checks this.
RECORD_TYPES = frozenset({
    "RUN_STARTED", "RUN_RESUMED", "LLM_REQUESTED", "LLM_RESPONDED", "TOOL_INTENT",
    "TOOL_STARTED", "APPROVAL_REQUESTED", "APPROVAL_GRANTED", "APPROVAL_DENIED",
    "TOOL_ATTEMPT_FAILED", "TOOL_RESULT", "RUN_COMPLETED", "RUN_FAILED", "RUN_CANCELLED",
})

_HEX = frozenset(b"0123456789abcdefABCDEF")


class CorruptLogError(Exception):
    """The log is damaged somewhere other than its last line. Recovery must stop here."""

    def __init__(self, message: str, offset: int) -> None:
        super().__init__(f"{message} (at byte {offset})")
        self.offset = offset


@dataclass(frozen=True)
class Record:
    seq: int
    type: str
    at: int
    data: dict[str, Any]

    def to_json(self) -> dict[str, Any]:
        return {"v": VERSION, "seq": self.seq, "type": self.type, "at": self.at, "data": self.data}


def encode(record: Record) -> bytes:
    body = _json.dumps(record.to_json()).encode("utf-8")
    return b"%08x " % zlib.crc32(body) + body + b"\n"


def _is_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _decode(line: bytes) -> Record | None:
    """A Record, or None for any line that is not a well-formed, checksum-valid record."""
    if len(line) < 10 or line[8:9] != b" " or not all(c in _HEX for c in line[:8]):
        return None
    body = line[9:]
    if zlib.crc32(body) != int(line[:8], 16):
        return None
    try:
        node = _json.loads(body)
    except ValueError:  # includes UnicodeDecodeError; the scan rules decide what a bad line means
        return None
    if not isinstance(node, dict) or node.get("v") != VERSION or not _is_int(node.get("v")):
        return None
    seq, kind, data = node.get("seq"), node.get("type"), node.get("data")
    if not _is_int(seq) or kind not in RECORD_TYPES or not isinstance(data, dict):
        return None
    at = node.get("at")
    return Record(seq, kind, at if _is_int(at) else 0, data)


def scan(data: bytes) -> tuple[list[Record], int]:
    """Returns the valid records and the byte length they cover.

    A bad line is acceptable only if no good line comes after it (a torn tail). A bad
    line followed by a good one is real corruption.
    """
    records: list[Record] = []
    pos = valid_length = 0
    first_bad = -1
    while pos < len(data):
        newline = data.find(b"\n", pos)
        if newline < 0:
            break  # the final line was cut off mid-write
        record = _decode(data[pos:newline])
        if record is None:
            if first_bad < 0:
                first_bad = pos
        else:
            if first_bad >= 0:
                raise CorruptLogError("Damaged record followed by valid records", first_bad)
            expected = len(records) + 1
            if record.seq != expected:
                raise CorruptLogError(f"Sequence gap: expected {expected} but found {record.seq}", pos)
            records.append(record)
            valid_length = newline + 1
        pos = newline + 1
    return records, valid_length


def read_only(path: Path) -> list[Record]:
    """Reads without changing the file: only the run's writer may repair a torn tail."""
    try:
        return scan(path.read_bytes())[0]
    except FileNotFoundError:
        return []


class StepLog:
    """An open log owned by this process. Hold run.lock before opening one."""

    def __init__(self, path: Path, fd: int, records: list[Record]) -> None:
        self.path = path
        self._fd = fd
        self._records = records
        self._mutex = threading.Lock()

    @classmethod
    def open_for_write(cls, path: Path) -> StepLog:
        path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(path, os.O_RDWR | os.O_CREAT, 0o644)
        try:
            size = os.fstat(fd).st_size
            records, valid_length = scan(os.pread(fd, size, 0))
            if valid_length < size:
                # Cut off the torn tail, and make the cut itself durable.
                os.ftruncate(fd, valid_length)
                os.fsync(fd)
            os.lseek(fd, valid_length, os.SEEK_SET)
        except BaseException:
            os.close(fd)
            raise
        return cls(path, fd, records)

    @property
    def records(self) -> list[Record]:
        with self._mutex:
            return list(self._records)

    def append(self, kind: str, data: dict[str, Any]) -> Record:
        if kind not in RECORD_TYPES:
            raise ValueError(f"Unknown record type {kind}")
        with self._mutex:
            record = Record(len(self._records) + 1, kind, time.time_ns() // 1_000_000, data)
            _fs.write_all(self._fd, encode(record))
            # fsync, not just write: write() only reaches the OS cache, lost on power failure.
            os.fsync(self._fd)
            self._records.append(record)
            return record

    def close(self) -> None:
        os.close(self._fd)

    def __enter__(self) -> StepLog:
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()


def create(path: Path, first: dict[str, Any]) -> None:
    """Writes RUN_STARTED atomically: a crash leaves no run or a complete one, never an empty log.

    The caller must hold the run's lock.
    """
    tmp = path.with_name(path.name + ".creating")
    tmp.unlink(missing_ok=True)
    with StepLog.open_for_write(tmp) as log:
        log.append("RUN_STARTED", first)
    os.replace(tmp, path)
    _fs.fsync_dir(path.parent)
