# SPDX-License-Identifier: Apache-2.0
"""The examples in examples/sdk: the keyless crash demo runs for real; the others,
which need a model API and its package, are only compiled here."""

from __future__ import annotations

import os
import py_compile
import signal
import subprocess
import sys
from pathlib import Path

import pytest

EXAMPLES = Path(__file__).resolve().parents[3] / "examples" / "sdk"


def test_crash_demo_dies_then_finishes_without_doubling_anything(tmp_path: Path) -> None:
    env = {k: v for k, v in os.environ.items() if not k.startswith("PURRSIST_")}
    run = lambda: subprocess.run([sys.executable, str(EXAMPLES / "crash_demo.py")], cwd=tmp_path, env=env,
                                 capture_output=True, text=True, timeout=120)
    first = run()
    assert first.returncode == -signal.SIGKILL, first.stderr
    second = run()
    assert second.returncode == 0, second.stderr
    assert "resuming run" in second.stderr
    assert "Tracker rows: 5 for 5 learning rates" in second.stdout
    assert (tmp_path / "reports" / "crash-demo.md").is_file()
    third = run()
    assert "already completed" in third.stderr and third.stdout == second.stdout


@pytest.mark.parametrize("name", ["gemini_agent.py", "groq_or_ollama_agent.py", "lab_tools.py"])
def test_example_compiles(name: str, tmp_path: Path) -> None:
    py_compile.compile(str(EXAMPLES / name), cfile=str(tmp_path / "out.pyc"), doraise=True)
