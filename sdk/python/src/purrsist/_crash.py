# SPDX-License-Identifier: Apache-2.0
"""Deliberate crashes at exact moments, for testing. Mirrors CrashPoints.java.

PURRSIST_CRASH_AT=EVENT:N kills this process with SIGKILL the N-th time EVENT happens.
EVENT is a record type (die right after appending it) or TOOL_EXEC (die after a step
ran but before its result was logged). SIGKILL, not sys.exit: exit runs finally blocks
and atexit hooks that could tidy up and hide bugs; a power cut does not tidy up.
"""

from __future__ import annotations

import os
import signal
import sys
from collections import Counter


class CrashPoints:
    def __init__(self, spec: str) -> None:
        self._event = ""
        self._occurrence = 0
        self._seen: Counter[str] = Counter()
        if spec.strip():
            event, sep, count = spec.partition(":")
            if not sep or not count.strip().isdigit():
                raise ValueError(f"PURRSIST_CRASH_AT must look like TOOL_EXEC:2, got {spec!r}")
            self._event, self._occurrence = event.strip(), int(count)

    @classmethod
    def from_environment(cls) -> CrashPoints:
        return cls(os.environ.get("PURRSIST_CRASH_AT", ""))

    def at(self, event: str) -> None:
        self._seen[event] += 1
        if event == self._event and self._seen[event] == self._occurrence:
            print(f"[purrsist] PURRSIST_CRASH_AT reached {event}:{self._occurrence}, killing", file=sys.stderr,
                  flush=True)
            os.kill(os.getpid(), signal.SIGKILL)
