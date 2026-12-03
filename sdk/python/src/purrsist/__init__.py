# SPDX-License-Identifier: Apache-2.0
"""Purrsist for your own agent loop: crash-safe, resumable steps.

    @purrsist.step()
    def ask_model(messages): ...

    @purrsist.workflow("my-agent")
    def main(goal): ...

After a crash, run the same script again: finished steps return their recorded
results instead of running again. The run folder format is docs/LOG_FORMAT.md.
"""

from ._decorators import step, step_key, workflow
from ._errors import (BudgetExceeded, Cancelled, Denied, InputsChanged, NotAnSdkRun, Permanent, StepFailed,
                      WorkflowChanged)
from ._lock import RunActiveError
from ._version import __version__

__all__ = [
    "BudgetExceeded", "Cancelled", "Denied", "InputsChanged", "NotAnSdkRun", "Permanent", "RunActiveError",
    "StepFailed", "WorkflowChanged", "__version__", "step", "step_key", "workflow",
]
