# SPDX-License-Identifier: Apache-2.0
"""Purrsist for your own agent loop: crash-safe, resumable steps. See sdk/python/README.md."""

from importlib.metadata import version as _version

# Read from the installed package metadata so pyproject.toml is the only place it is set.
__version__ = _version("purrsist")
