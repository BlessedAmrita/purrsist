# SPDX-License-Identifier: Apache-2.0
"""run.lock: "this run is being worked on by me". Mirrors RunLock.java.

fcntl.lockf takes a POSIX record lock, the same kind Java's FileChannel.lock uses on
Linux and macOS, so the two runtimes see each other's locks. fcntl.flock would not:
on Linux flock and fcntl locks are separate and never conflict.

An OS lock instead of a "locked" marker file because the OS drops it when the process
dies, even after kill -9; a marker file would be left behind and block the resume.
"""

from __future__ import annotations

import errno
import fcntl
import os
import threading
import time
from pathlib import Path

# A POSIX lock is released when its process closes ANY descriptor of the file. So this
# process must never open a lock file it already holds, not even to probe it.
_held: set[str] = set()
_held_mutex = threading.Lock()


class RunActiveError(RuntimeError):
    """Another live process holds the run's lock."""


def _key(path: Path) -> str:
    return os.path.realpath(path)


def _try_lock(fd: int) -> bool:
    try:
        fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except OSError as e:
        if e.errno in (errno.EACCES, errno.EAGAIN):
            return False  # held by another process: the expected "busy" answer
        raise


class RunLock:
    def __init__(self, path: Path, fd: int) -> None:
        self.path = path
        self._fd = fd

    @classmethod
    def acquire(cls, path: Path, wait_seconds: float = 2.0) -> RunLock:
        """Takes the lock, retrying briefly: the dashboard probes it for a moment to show
        whether a run is active, and a short retry avoids a false "busy"."""
        with _held_mutex:
            if _key(path) in _held:
                raise RunActiveError(f"Run is already active in this process (lock held: {path})")
            path.parent.mkdir(parents=True, exist_ok=True)
            fd = os.open(path, os.O_WRONLY | os.O_CREAT, 0o644)
            deadline = time.monotonic() + wait_seconds
            try:
                while not _try_lock(fd):
                    if time.monotonic() >= deadline:
                        raise RunActiveError(f"Run is already active in another process (lock held: {path})")
                    time.sleep(0.05)
            except BaseException:
                os.close(fd)
                raise
            _held.add(_key(path))
            return cls(path, fd)

    def close(self) -> None:
        with _held_mutex:
            _held.discard(_key(self.path))
            os.close(self._fd)  # closing releases the lock

    def __enter__(self) -> RunLock:
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()


def is_held(path: Path) -> bool:
    """True if some live process (this one included) holds the lock."""
    with _held_mutex:
        if _key(path) in _held:
            return True
        try:
            fd = os.open(path, os.O_WRONLY)
        except FileNotFoundError:
            return False
        try:
            return not _try_lock(fd)
        finally:
            os.close(fd)  # also releases the probe lock if we took it
