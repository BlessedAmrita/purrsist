# SPDX-License-Identifier: Apache-2.0
"""python -m purrsist: see, approve and cancel runs without Java.

Reads and writes the same files as the Java CLI and the dashboard, so all of them
can be mixed freely. Only approvals.jsonl and control.jsonl are written, never the log.
"""

from __future__ import annotations

import argparse
import sys
from datetime import datetime
from pathlib import Path

from . import _control, _json, _paths
from ._errors import LogInconsistent
from ._view import REPEAT_QUESTION, Summary, summarize
from ._wal import CorruptLogError

OK, ERROR, USAGE = 0, 1, 2


def _time(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000).strftime("%Y-%m-%d %H:%M:%S") if ms else "-"


def _short(value: object, limit: int = 100) -> str:
    text = value if isinstance(value, str) else _json.dumps(value)
    return text if len(text) <= limit else text[: limit - 3] + "..."


def _label(s: Summary) -> str:
    return ("INTERRUPTED" if s.interrupted and s.status == "RUNNING" else s.status) + ("*" if s.active else "")


def _list(runs: Path) -> int:
    ids = _paths.list_run_ids(runs)
    if not ids:
        print(f"No runs in {runs}")
        return OK
    print(f"{'RUN':<34} {'STATUS':<18} {'STEPS':<8} {'KIND':<5} NAME")
    for run_id in ids:
        try:
            s = summarize(_paths.RunPaths(runs, run_id))
        except (CorruptLogError, LogInconsistent) as e:
            # One damaged run must not hide the others; it is reported on its own row.
            print(f"{run_id:<34} {'CORRUPT':<18} {'-':<8} {'-':<5} {e}")
            continue
        print(f"{run_id:<34} {_label(s):<18} {f'{s.done}/{len(s.steps)}':<8} {s.source:<5} {s.name}")
    print("(* = a process is running it right now)")
    return OK


def _status(runs: Path, run_id: str) -> int:
    s = summarize(_paths.RunPaths(runs, run_id))
    print(f"{s.run_id}  {s.name}  ({'Python SDK' if s.source == 'sdk' else 'job.yaml'})")
    print(f"status:   {_label(s)}")
    print(f"inputs:   {_short(s.inputs, 200)}")
    print(f"started:  {_time(s.started_at)}    last record: {_time(s.updated_at)}")
    if s.detail:
        print(f"result:   {_short(s.detail, 300)}")
    print(f"steps:    {s.done} of {len(s.steps)} finished")
    for i, step in enumerate(s.steps):
        print(f"  {i:>3}  {step.status:<9} {step.tool} {_short(step.args, 80)}")
    for q in s.pending:
        question = REPEAT_QUESTION if q.repeat else "needs approval"
        decided = f" (decided: {'approve' if q.decided else 'deny'}, not picked up yet)" if q.decided is not None else ""
        print(f"waiting:  {q.tool} {question}{decided}\n          key {q.approval_key}")
        print(f"          python -m purrsist approve {s.run_id}    or    python -m purrsist deny {s.run_id}")
    if s.cancel_requested:
        print("cancel requested: the run stops before its next step")
    if s.interrupted and not s.pending:
        how = "run your script again (same command)" if s.source == "sdk" else f"purrsist resume {s.run_id}"
        print(f"not running: continue with {how}")
    return OK


def _decide(runs: Path, run_id: str, key: str | None, approve: bool) -> int:
    paths = _paths.RunPaths(runs, run_id)
    s = summarize(paths)
    if s.finished:
        print(f"Run {run_id} has already finished ({s.status}).", file=sys.stderr)
        return ERROR
    if key is None:
        if len(s.pending) != 1:
            keys = ", ".join(q.approval_key for q in s.pending)
            print("Nothing is waiting for approval." if not s.pending else f"Several steps are waiting; name one: {keys}",
                  file=sys.stderr)
            return ERROR
        key = s.pending[0].approval_key
    _control.record_decision(paths.approvals, key, approve, "python-cli")
    how = "run your script again" if s.source == "sdk" else f"purrsist resume {run_id}"
    print(f"{'Approved' if approve else 'Denied'} {key}. A waiting run picks this up; otherwise {how}.")
    return OK


def _cancel(runs: Path, run_id: str, reason: str | None) -> int:
    paths = _paths.RunPaths(runs, run_id)
    s = summarize(paths)
    if s.finished:
        print(f"Run {run_id} has already finished ({s.status}).", file=sys.stderr)
        return ERROR
    _control.request_cancel(paths.control, "python-cli", reason or "Cancelled from the command line")
    print("Cancel requested. A running run stops before its next step; otherwise when it is next started.")
    return OK


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="python -m purrsist", description="See, approve and cancel Purrsist runs.")
    parser.add_argument("--runs-dir", type=Path, help="runs folder (default: $PURRSIST_RUNS_DIR, else ./runs)")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("list", help="list runs")
    status = commands.add_parser("status", help="one run in detail (without a run id: list runs)")
    status.add_argument("run_id", nargs="?")
    for name, text in (("approve", "approve a waiting step"), ("deny", "deny a waiting step")):
        p = commands.add_parser(name, help=text)
        p.add_argument("run_id")
        p.add_argument("key", nargs="?", help="needed only when several steps are waiting")
    cancel = commands.add_parser("cancel", help="stop a run for good")
    cancel.add_argument("run_id")
    cancel.add_argument("--reason")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _parser().parse_args(argv)
    runs = args.runs_dir or _paths.runs_dir()
    if args.command == "list" or (args.command == "status" and args.run_id is None):
        return _list(runs)
    try:
        exists = _paths.RunPaths(runs, args.run_id).wal.is_file()
    except ValueError as e:  # an unsafe run id, e.g. "../x": a usage error, not a crash
        print(f"Error: {e}", file=sys.stderr)
        return USAGE
    if not exists:
        print(f"No run named {args.run_id} in {runs}", file=sys.stderr)
        return ERROR
    try:
        if args.command == "status":
            return _status(runs, args.run_id)
        if args.command in ("approve", "deny"):
            return _decide(runs, args.run_id, args.key, args.command == "approve")
        return _cancel(runs, args.run_id, args.reason)
    except (CorruptLogError, LogInconsistent) as e:
        # A damaged log is a fact to report plainly, not a Python traceback.
        print(f"Error: {e}", file=sys.stderr)
        return ERROR
