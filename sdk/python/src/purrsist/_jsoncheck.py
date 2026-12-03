# SPDX-License-Identifier: Apache-2.0
"""Step arguments and results must be JSON: no pickle (unsafe to load, unreadable from Java)."""

from __future__ import annotations

import hashlib
from typing import Any

from . import _json

ARGS_LIMIT = 65536
PREVIEW_CHARS = 2000

_HINT = ("Purrsist stores step arguments and results as JSON so it can replay them after a crash. "
         "Use dicts, lists, strings, numbers, booleans or None; for a model SDK's response "
         "object, return a plain dict (for example resp.model_dump()).")


def to_json(value: Any, what: str) -> Any:
    """The value as it will be replayed: JSON-encoded and decoded again.

    Returning this (not the original) on the first run too means code after a step sees
    the same thing on the first run and on replay: a tuple is a list both times.
    """
    try:
        return _json.loads(_json.dumps(value))
    except (TypeError, ValueError) as e:
        raise TypeError(f"{what} is not JSON-serializable: {e}. {_HINT}") from e


def check_args(step: str, arguments: dict[str, Any]) -> dict[str, Any]:
    """Checks each argument on its own so the error names the one that is wrong."""
    return {name: to_json(value, f"Argument '{name}' of step '{step}'") for name, value in arguments.items()}


def fingerprint(args: dict[str, Any]) -> str:
    """SHA-256 of the args with sorted keys, so the same args always hash the same."""
    return hashlib.sha256(_json.dumps(args, sort_keys=True).encode("utf-8")).hexdigest()


def for_log(args: dict[str, Any]) -> tuple[Any, bool]:
    """The args to store, and whether they were cut down. Big args (a whole chat history,
    sent again every step) would make the log grow with the square of the step count."""
    text = _json.dumps(args)
    if len(text.encode("utf-8")) <= ARGS_LIMIT:
        return args, False
    return {"truncated": True, "preview": text[:PREVIEW_CHARS]}, True
