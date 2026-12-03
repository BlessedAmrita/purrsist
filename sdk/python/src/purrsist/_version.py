# SPDX-License-Identifier: Apache-2.0
"""The installed version, read from package metadata so pyproject.toml is the only place it is set."""

from importlib.metadata import version

__version__ = version("purrsist")
