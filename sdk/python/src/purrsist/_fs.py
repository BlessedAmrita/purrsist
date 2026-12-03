# SPDX-License-Identifier: Apache-2.0
"""Durable low-level writes shared by the log and the JSONL files."""

from __future__ import annotations

import os
from pathlib import Path


def write_all(fd: int, data: bytes) -> None:
    """os.write may write fewer bytes than asked; loop until everything is written."""
    view = memoryview(data)
    while view:
        written = os.write(fd, view)
        view = view[written:]


def fsync_dir(path: Path) -> None:
    """A file's name lives in its folder, so a rename survives a power cut only after this."""
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def last_newline_end(fd: int, size: int) -> int:
    """Length of the file up to and including its last newline (0 if none).

    Reads backwards in blocks so a large file is not loaded to find its last line.
    """
    pos = size
    while pos > 0:
        start = max(0, pos - 4096)
        chunk = os.pread(fd, pos - start, start)
        i = chunk.rfind(b"\n")
        if i >= 0:
            return start + i + 1
        pos = start
    return 0
