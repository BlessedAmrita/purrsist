# SPDX-License-Identifier: Apache-2.0
"""Approvals, the "run it again?" question, and cancel, with a person played by a
thread that uses the real CLI (python -m purrsist) while the workflow waits."""

from __future__ import annotations

import threading
import time

import pytest

import purrsist
from purrsist import _runtime, cli
from purrsist._view import summarize

from conftest import Runs


class Crash(BaseException):
    """Stands in for kill -9 inside a step: nothing gets recorded after TOOL_STARTED."""


@pytest.fixture(autouse=True)
def real_short_pauses(monkeypatch: pytest.MonkeyPatch) -> None:
    # Waiting loops poll files; a tiny real pause keeps them from spinning.
    monkeypatch.setattr(_runtime, "sleep", lambda s: time.sleep(0.005))


def person(runs: Runs, *commands: list[str]) -> threading.Thread:
    """Waits until the run asks something, then runs each CLI command in turn."""
    def act() -> None:
        for command in commands:
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                ids = runs.ids()
                if ids and summarize(runs.paths(ids[-1])).pending:
                    break
                time.sleep(0.01)
            cli.main(["--runs-dir", str(runs.root), command[0], runs.ids()[-1], *command[1:]])
            time.sleep(0.05)  # let the run copy the decision before the next question
    thread = threading.Thread(target=act, daemon=True)
    thread.start()
    return thread


@pytest.fixture
def published() -> list[str]:
    return []


def test_needs_approval_waits_then_runs(runs: Runs, published: list[str]) -> None:
    @purrsist.step(safe_to_repeat=False, needs_approval=True)
    def publish(text: str) -> str:
        published.append(text)
        return "ok"

    @purrsist.workflow("approve")
    def main() -> str:
        return publish("report")

    helper = person(runs, ["approve"])
    assert main() == "ok"
    helper.join()
    assert published == ["report"]
    assert runs.types()[2:6] == ["APPROVAL_REQUESTED", "APPROVAL_GRANTED", "TOOL_STARTED", "TOOL_RESULT"]


def test_denied_and_caught_lets_the_workflow_carry_on(runs: Runs, published: list[str]) -> None:
    @purrsist.step(needs_approval=True)
    def publish(text: str) -> str:
        published.append(text)
        return "ok"

    @purrsist.workflow("deny-caught")
    def main() -> str:
        try:
            return publish("report")
        except purrsist.Denied as e:
            return f"skipped: {e.message}"

    helper = person(runs, ["deny"])
    assert main() == "skipped: A person denied this action"
    helper.join()
    assert published == []
    assert runs.types()[-1] == "RUN_COMPLETED"


def test_denied_and_uncaught_ends_the_run(runs: Runs) -> None:
    @purrsist.step(needs_approval=True)
    def publish() -> None:
        return None

    @purrsist.workflow("deny-uncaught")
    def main() -> None:
        publish()

    helper = person(runs, ["deny"])
    with pytest.raises(purrsist.Denied):
        main()
    helper.join()
    last = runs.records()[-1]
    assert last.type == "RUN_FAILED" and "Approval denied" in last.data["reason"]


def test_waiting_survives_a_restart_without_asking_twice(runs: Runs, monkeypatch: pytest.MonkeyPatch) -> None:
    ran = []

    @purrsist.step(needs_approval=True)
    def publish() -> str:
        ran.append(1)
        return "ok"

    @purrsist.workflow("restart-wait")
    def main() -> str:
        return publish()

    def interrupted(seconds: float) -> None:
        raise KeyboardInterrupt  # the person pressed Ctrl+C while the script waited
    monkeypatch.setattr(_runtime, "sleep", interrupted)
    with pytest.raises(KeyboardInterrupt):
        main()
    assert cli.main(["--runs-dir", str(runs.root), "approve", runs.ids()[0]]) == 0
    assert main() == "ok"
    assert ran == [1]
    assert runs.types().count("APPROVAL_REQUESTED") == 1


def test_uncertain_step_asks_before_running_again(runs: Runs) -> None:
    sent = []
    crash = {"on": True}

    @purrsist.step(safe_to_repeat=False)
    def send_email(to: str) -> str:
        sent.append(to)
        if crash["on"]:
            raise Crash()
        return "sent"

    @purrsist.workflow("uncertain")
    def main() -> str:
        return send_email("a@example.com")

    with pytest.raises(Crash):
        main()
    crash["on"] = False
    helper = person(runs, ["approve"])
    assert main() == "sent"
    helper.join()
    assert sent == ["a@example.com", "a@example.com"], "a person chose to run it again"
    request = next(r for r in runs.records() if r.type == "APPROVAL_REQUESTED")
    assert request.data["repeat"] is True and request.data["approvalKey"].endswith("~repeat1")


def test_cancel_while_waiting_for_approval(runs: Runs) -> None:
    @purrsist.step(needs_approval=True)
    def publish() -> None:
        return None

    @purrsist.workflow("cancel-wait")
    def main() -> None:
        publish()

    helper = person(runs, ["cancel", "--reason", "changed my mind"])
    with pytest.raises(purrsist.Cancelled, match="changed my mind"):
        main()
    helper.join()
    assert runs.records()[-1].type == "RUN_CANCELLED"


def test_cancel_takes_effect_before_the_next_step(runs: Runs) -> None:
    ran = []

    @purrsist.step()
    def s(i: int) -> int:
        ran.append(i)
        if i == 0:
            assert cli.main(["--runs-dir", str(runs.root), "cancel", runs.ids()[0]]) == 0
        return i

    @purrsist.workflow("cancel-between")
    def main() -> None:
        s(0)
        s(1)

    with pytest.raises(purrsist.Cancelled):
        main()
    assert ran == [0]
    assert runs.types()[-1] == "RUN_CANCELLED"
    assert cli.main(["--runs-dir", str(runs.root), "cancel", runs.ids()[0]]) == 1, "already finished"



def test_cancelled_interrupted_run_does_not_block_new_calls(runs: Runs) -> None:
    @purrsist.step()
    def s(goal: str) -> str:
        return goal

    @purrsist.workflow("cancel-stale")
    def main(goal: str) -> str:
        s(goal)
        if goal == "old":
            raise Crash()
        return goal

    with pytest.raises(Crash):
        main("old")
    old = runs.ids()[0]
    assert cli.main(["--runs-dir", str(runs.root), "cancel", old]) == 0
    assert main("new") == "new", "no InputsChanged: the cancelled run is closed first"
    assert runs.types(old)[-1] == "RUN_CANCELLED"
