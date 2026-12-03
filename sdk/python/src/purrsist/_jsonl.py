# SPDX-License-Identifier: Apache-2.0
"""approvals.jsonl and control.jsonl: one JSON object per line. Mirrors JsonlFile.java.

Several processes append (dashboard, both CLIs), so each append holds an exclusive
lockf lock on the file: the same lock kind Java takes, so they exclude each other.
"""

from __future__ import annotations

import fcntl
import os
import threading
from pathlib import Path
from typing import Any

from . import _fs, _json
from ._wal import CorruptLogError

# POSIX locks are per process, so they do not stop two threads of this process.
_append_mutex = threading.Lock()


def append(path: Path, value: dict[str, Any]) -> None:
    line = (_json.dumps(value) + "\n").encode("utf-8")
    path.parent.mkdir(parents=True, exist_ok=True)
    with _append_mutex:
        fd = os.open(path, os.O_RDWR | os.O_CREAT, 0o644)
        try:
            fcntl.lockf(fd, fcntl.LOCK_EX)
            # Repair a torn last line first, so the new line is never glued onto half an old one.
            size = os.fstat(fd).st_size
            end = _fs.last_newline_end(fd, size)
            if end < size:
                os.ftruncate(fd, end)
            os.lseek(fd, end, os.SEEK_SET)
            _fs.write_all(fd, line)
            os.fsync(fd)
        finally:
            os.close(fd)  # releases the lock


def read_all(path: Path) -> list[Any]:
    """All complete lines. A final line without a newline is a torn write and is ignored."""
    try:
        data = path.read_bytes()
    except FileNotFoundError:
        return []
    values = []
    start = 0
    for raw in data.split(b"\n")[:-1]:
        text = raw.strip()
        if text:
            try:
                values.append(_json.loads(text))
            except ValueError as e:
                raise CorruptLogError(f"Unreadable line in {path.name}", start) from e
        start += len(raw) + 1
    return values
