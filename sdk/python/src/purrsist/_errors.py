# SPDX-License-Identifier: Apache-2.0
"""Everything the SDK raises into user code."""

from __future__ import annotations


class Permanent(Exception):
    """Raise inside a step to say "retrying will not help". The failure is recorded and
    replayed on every resume, so the step never runs again in this run."""


class StepFailed(Exception):
    """A step failed after its retries, or permanently.

    The workflow always receives this type, on the first run and on replay alike,
    because the original exception cannot be rebuilt from the log (that would need
    pickle). On the live run the original exception is kept as __cause__.
    """

    def __init__(self, step: str, error_type: str, message: str, permanent: bool) -> None:
        super().__init__(f"Step '{step}' failed: {error_type}: {message}")
        self.step = step
        self.error_type = error_type
        self.message = message
        self.permanent = permanent


class Denied(StepFailed):
    """A person refused the step's approval, or refused to run an uncertain call again.

    Catch it to carry on without the step. If it escapes the workflow, the run ends
    (rerunning would only replay the same refusal).
    """

    def __init__(self, step: str, message: str) -> None:
        super().__init__(step, "Denied", message, permanent=True)


class WorkflowChanged(Exception):
    """On resume, the workflow called different steps (or args) than the log recorded."""


class InputsChanged(Exception):
    """The workflow was called with different inputs than its unfinished run."""


class NotAnSdkRun(Exception):
    """The run belongs to a job.yaml (Java) run; only the Java runtime can continue it."""


class LogInconsistent(Exception):
    """The checksums are fine but the records make no sense together: a bug, not a crash."""


class Cancelled(BaseException):
    """A person cancelled the run. A BaseException, like KeyboardInterrupt, so that an
    `except Exception` in the agent loop cannot swallow it and keep going."""


class BudgetExceeded(BaseException):
    """The workflow used up its max_steps. A BaseException for the same reason as Cancelled."""
