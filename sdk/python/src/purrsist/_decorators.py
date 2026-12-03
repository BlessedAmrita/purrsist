# SPDX-License-Identifier: Apache-2.0
"""@workflow and @step: the public face of the runtime in _runtime.py."""

from __future__ import annotations

import contextlib
import functools
import inspect
import threading
from collections.abc import Callable, Iterator
from contextvars import ContextVar
from typing import Any, TypeVar

from . import _jsoncheck, _runtime
from ._runtime import Completed, Execute, Run, StepCall, StepSpec, Wait

F = TypeVar("F", bound=Callable[..., Any])

_current: ContextVar[Run | None] = ContextVar("purrsist_run", default=None)
_in_step: ContextVar[bool] = ContextVar("purrsist_in_step", default=False)
_step_key: ContextVar[str | None] = ContextVar("purrsist_step_key", default=None)

# Threads running a workflow right now. Threads do not inherit context variables, so a
# step called from a worker thread would otherwise run unrecorded without anyone noticing.
_workflow_threads: set[int] = set()
_threads_mutex = threading.Lock()


def step_key() -> str:
    """The idempotency key of the step running now: the same on every attempt and resume."""
    key = _step_key.get()
    if key is None:
        raise RuntimeError("purrsist.step_key() only works inside a step that runs within a workflow")
    return key


def _active_run() -> Run | None:
    """The run a step call belongs to, or None to run it as a plain function call."""
    if _in_step.get():
        return None  # a step called by a step is part of the outer step, as in DBOS
    run = _current.get()
    if run is None:
        with _threads_mutex:
            busy = bool(_workflow_threads) and threading.get_ident() not in _workflow_threads
        if busy:
            raise RuntimeError("A step was called from a different thread than its workflow. Purrsist runs one step "
                               "at a time, from the workflow itself: call steps directly, not from worker threads.")
    return run


@contextlib.contextmanager
def _executing(key: str) -> Iterator[None]:
    in_step, step_key_token = _in_step.set(True), _step_key.set(key)
    try:
        yield
    finally:
        _step_key.reset(step_key_token)
        _in_step.reset(in_step)


def step(*, name: str | None = None, safe_to_repeat: bool = True, needs_approval: bool = False,
         honors_key: bool = False, retries: int = 0) -> Callable[[F], F]:
    """Makes a function a durable step: once it has finished, a resumed workflow gets the
    recorded result instead of running it again.

    safe_to_repeat: False for side effects (sending, publishing, paying). Such a step logs
        that it started; if a crash hides whether it finished, a person is asked before it
        runs again, unless honors_key is True.
    honors_key: the step passes purrsist.step_key() to a service that ignores repeats of
        the same key, so running it again after a crash is safe.
    needs_approval: a person must approve before every first run of this step.
    retries: extra attempts after an exception, with backoff (1s, 2s, 4s ... 30s).
    """
    if retries < 0:
        raise ValueError("retries must be 0 or more")

    def decorate(fn: F) -> F:
        spec = StepSpec(name or fn.__qualname__, safe_to_repeat, needs_approval, honors_key, retries)
        signature = inspect.signature(fn)

        def begin(run: Run, args: tuple[Any, ...], kwargs: dict[str, Any]) -> StepCall:
            # Checked before anything is logged or run, so a bad argument costs nothing.
            arguments = _jsoncheck.check_args(spec.name, dict(signature.bind(*args, **kwargs).arguments))
            return run.begin_step(spec, arguments)

        if inspect.iscoroutinefunction(fn):
            @functools.wraps(fn)
            async def async_wrapper(*args: Any, **kwargs: Any) -> Any:
                run = _active_run()
                if run is None:
                    return await fn(*args, **kwargs)
                call = begin(run, args, kwargs)
                try:
                    while True:
                        action = call.next()
                        if isinstance(action, Wait):
                            await _runtime.async_sleep(action.seconds)
                        elif isinstance(action, Execute):
                            with _executing(call.key):
                                try:
                                    value = await fn(*args, **kwargs)
                                except Exception as e:
                                    call.failed(e)
                                    continue
                            call.succeeded(value)
                        else:
                            return action.unwrap()
                finally:
                    run.end_step()
            return async_wrapper  # type: ignore[return-value]

        @functools.wraps(fn)
        def wrapper(*args: Any, **kwargs: Any) -> Any:
            run = _active_run()
            if run is None:
                return fn(*args, **kwargs)
            call = begin(run, args, kwargs)
            try:
                while True:
                    action = call.next()
                    if isinstance(action, Wait):
                        _runtime.sleep(action.seconds)
                    elif isinstance(action, Execute):
                        with _executing(call.key):
                            try:
                                value = fn(*args, **kwargs)
                            except Exception as e:
                                call.failed(e)
                                continue
                        call.succeeded(value)
                    else:
                        return action.unwrap()
            finally:
                run.end_step()
        return wrapper  # type: ignore[return-value]

    return decorate


def _inputs(name: str, args: tuple[Any, ...], kwargs: dict[str, Any]) -> dict[str, Any]:
    return {"args": [_jsoncheck.to_json(v, f"Input #{i} of workflow '{name}'") for i, v in enumerate(args)],
            "kwargs": {k: _jsoncheck.to_json(v, f"Input '{k}' of workflow '{name}'") for k, v in kwargs.items()}}


@contextlib.contextmanager
def _running(run: Run) -> Iterator[None]:
    token = _current.set(run)
    me = threading.get_ident()
    with _threads_mutex:
        _workflow_threads.add(me)
    try:
        yield
    finally:
        with _threads_mutex:
            _workflow_threads.discard(me)
        _current.reset(token)
        run.close()


def workflow(name: str | None = None, *, max_steps: int = 200) -> Callable[[F], F]:
    """Makes a function a resumable workflow.

    Calling it continues the newest unfinished run of this workflow (in ./runs, or
    PURRSIST_RUNS_DIR). If the newest finished run with the same inputs completed, its
    recorded result is returned and nothing runs again (like a DBOS workflow ID).
    Otherwise a new run starts. PURRSIST_FRESH=1 always starts a new one.
    Code between steps must be deterministic: anything random, time-based or I/O goes
    inside a step, because on resume the steps must come in the same order with the
    same arguments.
    """
    if max_steps < 1:
        raise ValueError("max_steps must be 1 or more")

    def decorate(fn: F) -> F:
        workflow_name = name or fn.__qualname__

        if inspect.iscoroutinefunction(fn):
            @functools.wraps(fn)
            async def async_wrapper(*args: Any, **kwargs: Any) -> Any:
                if _current.get() is not None:
                    return await fn(*args, **kwargs)  # nested: its steps belong to the outer run
                run = Run.open(workflow_name, _inputs(workflow_name, args, kwargs), max_steps)
                if isinstance(run, Completed):
                    return run.output
                with _running(run):
                    try:
                        result = await fn(*args, **kwargs)
                    except BaseException as e:
                        run.failed(e)
                        raise
                    return run.complete(result)
            return async_wrapper  # type: ignore[return-value]

        @functools.wraps(fn)
        def wrapper(*args: Any, **kwargs: Any) -> Any:
            if _current.get() is not None:
                return fn(*args, **kwargs)  # nested: its steps belong to the outer run
            run = Run.open(workflow_name, _inputs(workflow_name, args, kwargs), max_steps)
            if isinstance(run, Completed):
                return run.output
            with _running(run):
                try:
                    result = fn(*args, **kwargs)
                except BaseException as e:
                    run.failed(e)
                    raise
                return run.complete(result)
        return wrapper  # type: ignore[return-value]

    return decorate
