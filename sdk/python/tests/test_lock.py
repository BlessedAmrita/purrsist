# SPDX-License-Identifier: Apache-2.0
import subprocess
import sys
from pathlib import Path

import pytest

from purrsist._lock import RunActiveError, RunLock, is_held

HOLDER = """
import sys, time
from pathlib import Path
from purrsist._lock import RunLock
lock = RunLock.acquire(Path(sys.argv[1]))
print("locked", flush=True)
sys.stdin.read()  # hold until the test closes our stdin
"""


@pytest.fixture
def held_elsewhere(tmp_path: Path):
    path = tmp_path / "run.lock"
    proc = subprocess.Popen([sys.executable, "-c", HOLDER, str(path)],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    assert proc.stdout.readline().strip() == "locked"
    yield path, proc
    proc.stdin.close()
    proc.wait(timeout=10)


def test_lock_held_by_another_process_blocks_acquire(held_elsewhere) -> None:
    path, _ = held_elsewhere
    assert is_held(path)
    with pytest.raises(RunActiveError, match="another process"):
        RunLock.acquire(path, wait_seconds=0.2)


def test_lock_is_released_when_holder_is_killed(held_elsewhere) -> None:
    path, proc = held_elsewhere
    proc.kill()  # SIGKILL: no cleanup runs, the OS drops the lock
    proc.wait(timeout=10)
    with RunLock.acquire(path, wait_seconds=1.0):
        pass


def test_probing_own_lock_does_not_release_it(tmp_path: Path) -> None:
    path = tmp_path / "run.lock"
    with RunLock.acquire(path):
        # Opening and closing the file here would drop a POSIX lock; is_held must not.
        assert is_held(path)
        with pytest.raises(RunActiveError, match="this process"):
            RunLock.acquire(path, wait_seconds=0)
        out = subprocess.run([sys.executable, "-c",
                              "import sys; from pathlib import Path; from purrsist._lock import is_held;"
                              "print(is_held(Path(sys.argv[1])))", str(path)],
                             capture_output=True, text=True, check=True)
        assert out.stdout.strip() == "True"
    assert not is_held(path)
