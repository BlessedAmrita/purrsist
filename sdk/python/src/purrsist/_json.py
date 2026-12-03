# SPDX-License-Identifier: Apache-2.0
"""The one JSON dialect used in run files, so every writer produces bytes Java can read."""

from __future__ import annotations

import json
from typing import Any


def dumps(value: Any, *, sort_keys: bool = False) -> str:
    # allow_nan=False: Python would otherwise write NaN/Infinity, which is not JSON and
    # which the Java reader (Jackson) rejects. ensure_ascii=False keeps text readable;
    # the checksum covers the UTF-8 bytes either way.
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False,
                      allow_nan=False, sort_keys=sort_keys)


def _reject_constant(name: str) -> Any:
    raise ValueError(f"{name} is not valid JSON")


def loads(text: str | bytes) -> Any:
    """Parses strictly: NaN and Infinity are refused, as Java refuses them."""
    return json.loads(text, parse_constant=_reject_constant)
