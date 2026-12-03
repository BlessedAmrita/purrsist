# SPDX-License-Identifier: Apache-2.0
"""@workflow / @step in one process. A "crash" here is an exception that escapes the
workflow; real kill -9 crashes are in test_crash.py."""

from __future__ import annotations

import asyncio
from collections import Counter

import pytest

import purrsist
from purrsist import _paths, _wal

from conftest import Runs


class Boom(Exception):
    pass


def test_replay_returns_recorded_results_without_running(runs: Runs) -> None:
    calls: Counter[str] = Counter()
    crash = {"on": True}

    @purrsist.step()
    def double(x: int) -> int:
        calls["double"] += 1
        return x * 2

    @purrsist.workflow("replay")
    def main(n: int) -> list[int]:
        out = [double(i) for i in range(n)]
        if crash["on"]:
            raise Boom("crash after the steps")
        return out

    with pytest.raises(Boom):
        main(3)
    assert calls["double"] == 3
    crash["on"] = False
    assert main(3) == [0, 2, 4]
    assert calls["double"] == 3, "finished steps must not run again"
    assert len(runs.ids()) == 1
    assert runs.types()[-2:] == ["RUN_RESUMED", "RUN_COMPLETED"]


def test_completed_run_returns_its_recorded_result(runs: Runs, monkeypatch: pytest.MonkeyPatch,
                                                  capsys: pytest.CaptureFixture[str]) -> None:
    calls: Counter[int] = Counter()

    @purrsist.step(safe_to_repeat=False)
    def send(i: int) -> str:
        calls[i] += 1
        return f"sent {i}"

    @purrsist.workflow("done-once")
    def main(i: int) -> str:
        return send(i)

    assert main(1) == "sent 1"
    capsys.readouterr()
    assert main(1) == "sent 1", "same inputs after completion: the recorded result"
    assert "already completed at" in capsys.readouterr().err
    assert calls[1] == 1 and len(runs.ids()) == 1
    assert main(2) == "sent 2", "different inputs are different work"
    assert len(runs.ids()) == 2
    monkeypatch.setenv("PURRSIST_FRESH", "1")
    assert main(1) == "sent 1"
    assert calls[1] == 2 and len(runs.ids()) == 3


def test_failed_run_is_not_reused(runs: Runs) -> None:
    @purrsist.step()
    def s(i: int) -> int:
        return i

    @purrsist.workflow("budget-again", max_steps=1)
    def main() -> None:
        s(0)
        s(1)

    for _ in range(2):
        with pytest.raises(purrsist.BudgetExceeded):
            main()
    assert len(runs.ids()) == 2, "only a completed run is returned again"


def test_first_run_returns_the_same_json_value_as_replay(runs: Runs) -> None:
    @purrsist.step()
    def make() -> dict:
        return {"pair": (1, 2), 3: "x"}

    @purrsist.workflow("roundtrip")
    def main() -> dict:
        return make()

    assert main() == {"pair": [1, 2], "3": "x"}


def test_changed_step_order_is_detected(runs: Runs) -> None:
    @purrsist.step()
    def a() -> int:
        return 1

    @purrsist.step()
    def b() -> int:
        return 2

    order = [a, b]

    @purrsist.workflow("order")
    def main() -> None:
        for s in order:
            s()
        raise Boom()

    with pytest.raises(Boom):
        main()
    order.reverse()
    with pytest.raises(purrsist.WorkflowChanged, match="step #0 was 'test_changed_step_order_is_detected.<locals>.a'"):
        main()


def test_changed_step_args_are_detected(runs: Runs) -> None:
    value = {"x": 1}

    @purrsist.step()
    def use(x: int) -> int:
        return x

    @purrsist.workflow("args")
    def main() -> None:
        use(value["x"])
        raise Boom()

    with pytest.raises(Boom):
        main()
    value["x"] = 2
    with pytest.raises(purrsist.WorkflowChanged, match="different arguments.*PURRSIST_FRESH=1"):
        main()


def test_workflow_returning_early_on_resume_is_detected(runs: Runs) -> None:
    steps = {"n": 2}

    @purrsist.step()
    def s(i: int) -> int:
        return i

    @purrsist.workflow("short")
    def main() -> None:
        for i in range(steps["n"]):
            s(i)
        if steps["n"] == 2:
            raise Boom()

    with pytest.raises(Boom):
        main()
    steps["n"] = 1
    with pytest.raises(purrsist.WorkflowChanged, match="returned after 1 step"):
        main()


def test_non_json_argument_fails_before_the_step_runs(runs: Runs) -> None:
    ran = []

    @purrsist.step()
    def save(name: str, data: object) -> None:
        ran.append(1)

    @purrsist.workflow("json")
    def main() -> None:
        save("ok", object())

    with pytest.raises(TypeError, match="Argument 'data' of step '.*save' is not JSON-serializable"):
        main()
    assert ran == []
    assert "TOOL_INTENT" not in runs.types()


def test_non_json_input_is_named(runs: Runs) -> None:
    @purrsist.workflow("inputs")
    def main(goal: str, extra: object = None) -> None:
        return None

    with pytest.raises(TypeError, match="Input 'extra' of workflow 'inputs'"):
        main("g", extra={1, 2})


def test_different_inputs_need_a_fresh_run(runs: Runs, monkeypatch: pytest.MonkeyPatch) -> None:
    @purrsist.step()
    def s() -> int:
        return 1

    @purrsist.workflow("goal")
    def main(goal: str) -> str:
        s()
        if goal == "first":
            raise Boom()
        return goal

    with pytest.raises(Boom):
        main("first")
    with pytest.raises(purrsist.InputsChanged, match="PURRSIST_FRESH=1"):
        main("second")
    monkeypatch.setenv("PURRSIST_FRESH", "1")
    assert main("second") == "second"
    assert len(runs.ids()) == 2


def test_retries_then_success(runs: Runs) -> None:
    attempts = []

    @purrsist.step(retries=3)
    def flaky() -> str:
        attempts.append(1)
        if len(attempts) < 3:
            raise ConnectionError("try again")
        return "ok"

    @purrsist.workflow("retry")
    def main() -> str:
        return flaky()

    assert main() == "ok"
    assert len(attempts) == 3
    assert runs.types().count("TOOL_ATTEMPT_FAILED") == 2


def test_retries_exhausted_raise_step_failed_with_original_details(runs: Runs) -> None:
    @purrsist.step(retries=1)
    def broken() -> None:
        raise ValueError("bad value")

    @purrsist.workflow("exhausted")
    def main() -> None:
        broken()

    with pytest.raises(purrsist.StepFailed) as info:
        main()
    e = info.value
    assert (e.error_type, e.message, e.permanent) == ("ValueError", "bad value", False)
    assert isinstance(e.__cause__, ValueError)
    last = runs.records()[-1]
    assert last.type == "TOOL_ATTEMPT_FAILED" and last.data["raised"] is True
    assert "TOOL_RESULT" not in runs.types(), "not recorded until the workflow moves past it"


def test_uncaught_failure_is_retried_fresh_after_the_bug_is_fixed(runs: Runs) -> None:
    fixed = {"yes": False}

    @purrsist.step()
    def work() -> str:
        if not fixed["yes"]:
            raise RuntimeError("bug")
        return "done"

    @purrsist.workflow("fixme")
    def main() -> str:
        return work()

    with pytest.raises(purrsist.StepFailed):
        main()
    fixed["yes"] = True
    assert main() == "done"
    assert len(runs.ids()) == 1


def test_caught_failure_is_recorded_and_replayed(runs: Runs) -> None:
    calls: Counter[str] = Counter()
    crash = {"on": True}

    @purrsist.step()
    def broken() -> None:
        calls["broken"] += 1
        raise KeyError("k")

    @purrsist.step()
    def after(msg: str) -> str:
        return msg

    @purrsist.workflow("caught")
    def main() -> str:
        try:
            broken()
        except purrsist.StepFailed as e:
            note = after(e.error_type)
        if crash["on"]:
            raise Boom()
        return note

    with pytest.raises(Boom):
        main()
    results = [r for r in runs.records() if r.type == "TOOL_RESULT"]
    assert results[0].data["status"] == "FAILED" and results[0].data["errorType"] == "KeyError"
    crash["on"] = False
    assert main() == "KeyError"
    assert calls["broken"] == 1, "a failure the workflow moved past is replayed, not rerun"


def test_permanent_is_not_retried_and_is_remembered(runs: Runs) -> None:
    calls = []

    @purrsist.step(retries=5)
    def refuse() -> None:
        calls.append(1)
        raise purrsist.Permanent("never works")

    @purrsist.workflow("permanent")
    def main() -> None:
        refuse()

    for _ in range(2):
        with pytest.raises(purrsist.StepFailed) as info:
            main()
        assert info.value.permanent and info.value.message == "never works"
    assert calls == [1]


def test_step_key_is_stable_across_resume_and_outside_steps_is_an_error(runs: Runs) -> None:
    seen = []
    crash = {"on": True}

    class Crash(BaseException):
        pass

    @purrsist.step(safe_to_repeat=False, honors_key=True)
    def charge() -> str:
        seen.append(purrsist.step_key())
        if crash["on"]:
            raise Crash()  # dies mid-call, like kill -9: nothing recorded after TOOL_STARTED
        return "charged"

    @purrsist.workflow("keys")
    def main() -> str:
        return charge()

    with pytest.raises(Crash):
        main()
    crash["on"] = False
    assert main() == "charged"
    assert len(seen) == 2 and seen[0] == seen[1] == f"{runs.ids()[0]}:0:0"
    assert "APPROVAL_REQUESTED" not in runs.types(), "honors_key: no need to ask a person"
    with pytest.raises(RuntimeError, match="step_key"):
        purrsist.step_key()


def test_steps_outside_a_workflow_and_nested_steps_are_plain_calls(runs: Runs) -> None:
    @purrsist.step()
    def inner(x: int) -> int:
        return x + 1

    @purrsist.step()
    def outer(x: int) -> int:
        return inner(x) * 10

    assert outer(1) == 20
    assert runs.ids() == []

    @purrsist.workflow("nested")
    def main() -> int:
        return outer(1)

    assert main() == 20
    assert [r.data["tool"] for r in runs.records() if r.type == "TOOL_INTENT"] == [outer.__qualname__]


def test_async_workflow_and_steps(runs: Runs) -> None:
    calls = []
    crash = {"on": True}

    @purrsist.step()
    async def fetch(i: int) -> int:
        calls.append(i)
        await asyncio.sleep(0)
        return i * i

    @purrsist.step()
    def sync_step(x: int) -> int:
        return x + 1

    @purrsist.workflow("async")
    async def main() -> int:
        total = sync_step(await fetch(2)) + await fetch(3)
        if crash["on"]:
            raise Boom()
        return total

    with pytest.raises(Boom):
        asyncio.run(main())
    crash["on"] = False
    assert asyncio.run(main()) == 14
    assert calls == [2, 3]


def test_parallel_steps_are_refused(runs: Runs) -> None:
    @purrsist.step()
    async def slow(i: int) -> int:
        await asyncio.sleep(0.01)
        return i

    @purrsist.workflow("parallel")
    async def main() -> None:
        await asyncio.gather(slow(1), slow(2))

    with pytest.raises(RuntimeError, match="one step at a time"):
        asyncio.run(main())


def test_step_called_from_a_worker_thread_is_refused(runs: Runs) -> None:
    from concurrent.futures import ThreadPoolExecutor

    @purrsist.step()
    def s() -> int:
        return 1

    @purrsist.workflow("threads")
    def main() -> int:
        with ThreadPoolExecutor(1) as pool:
            return pool.submit(s).result()

    with pytest.raises(RuntimeError, match="different thread"):
        main()


def test_step_budget_ends_the_run(runs: Runs) -> None:
    @purrsist.step()
    def s(i: int) -> int:
        return i

    @purrsist.workflow("budget", max_steps=2)
    def main() -> None:
        for i in range(5):
            s(i)

    with pytest.raises(purrsist.BudgetExceeded, match="max_steps=2"):
        main()
    assert runs.records()[-1].type == "RUN_FAILED"
    assert runs.types().count("TOOL_INTENT") == 2


def test_large_args_are_stored_as_hash_and_preview(runs: Runs) -> None:
    big = "x" * 70000

    @purrsist.step()
    def ask(history: str) -> int:
        return len(history)

    @purrsist.workflow("big")
    def main(n: int) -> int:
        return ask(big)

    assert main(1) == 70000
    intent = next(r for r in runs.records() if r.type == "TOOL_INTENT")
    assert intent.data["argsTruncated"] is True
    assert intent.data["args"]["truncated"] is True and len(intent.data["args"]["preview"]) == 2000
    assert len(intent.data["argsSha256"]) == 64


def test_refuses_a_java_run_with_the_same_name(runs: Runs) -> None:
    java = _paths.RunPaths(runs.root, "run-java-1")
    java.run_dir.mkdir(parents=True)
    _wal.create(java.wal, {"runId": java.run_id, "baseDir": "/tmp", "job": {"name": "shared-name"}})
    # A Java step with two tool calls: not a shape the SDK's own fold accepts.
    with _wal.StepLog.open_for_write(java.wal) as log:
        log.append("LLM_REQUESTED", {"step": 0})
        log.append("LLM_RESPONDED", {"step": 0, "toolCalls": [], "text": "", "raw": None, "tokens": 1})
        for index in range(2):
            log.append("TOOL_INTENT", {"key": f"run-java-1:0:{index}", "step": 0, "index": index,
                                       "tool": "t", "args": {}})

    @purrsist.workflow("shared-name")
    def main() -> None:
        return None

    with pytest.raises(purrsist.NotAnSdkRun, match="purrsist resume run-java-1"):
        main()
    assert len(runs.types("run-java-1")) == 5, "the Java run is left untouched"
