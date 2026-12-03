# SPDX-License-Identifier: Apache-2.0
from __future__ import annotations

import subprocess
import sys

import pytest

import purrsist
from purrsist import cli

from conftest import Runs


class Boom(Exception):
    pass


def make_run(runs: Runs) -> str:
    @purrsist.step()
    def ask(i: int) -> dict:
        return {"answer": i}

    @purrsist.workflow("cli-demo")
    def main(goal: str) -> None:
        ask(1)
        ask(2)
        raise Boom()

    with pytest.raises(Boom):
        main("demo goal")
    return runs.ids()[0]


def test_list_and_status(runs: Runs, capsys: pytest.CaptureFixture[str]) -> None:
    run_id = make_run(runs)
    assert cli.main(["list"]) == 0
    out = capsys.readouterr().out
    assert run_id in out and "INTERRUPTED" in out and "2/2" in out and "cli-demo" in out
    assert cli.main(["status", run_id]) == 0
    out = capsys.readouterr().out
    assert "demo goal" in out and "2 of 2 finished" in out and "run your script again" in out


def test_errors_are_plain(runs: Runs, capsys: pytest.CaptureFixture[str]) -> None:
    run_id = make_run(runs)
    assert cli.main(["status", "nope"]) == 1
    assert cli.main(["status", "../etc"]) == 2
    assert cli.main(["approve", run_id]) == 1
    assert "Nothing is waiting" in capsys.readouterr().err


def test_list_reports_a_corrupt_run_on_its_own_row(runs: Runs, capsys: pytest.CaptureFixture[str]) -> None:
    run_id = make_run(runs)
    wal = runs.paths(run_id).wal
    lines = wal.read_bytes().split(b"\n")
    lines[1] = lines[1].replace(b"ask", b"ASK")
    wal.write_bytes(b"\n".join(lines))
    assert cli.main(["list"]) == 0
    assert "CORRUPT" in capsys.readouterr().out
    assert cli.main(["status", run_id]) == 1


def test_runs_as_a_module(runs: Runs) -> None:
    done = subprocess.run([sys.executable, "-m", "purrsist", "list"], capture_output=True, text=True)
    assert done.returncode == 0 and "No runs" in done.stdout
