#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A tiny experiment tracker, served over MCP (Model Context Protocol), stdio transport.

It stands in for any real MCP server (MLflow-style trackers, the MATLAB MCP server,
a ticketing system): something with a side effect that Purrsist does not control.

Tools:
  log_experiment    appends one entry to experiments.jsonl  (NOT safe to repeat)
  list_experiments  reads them back                          (read-only)

Flags:
  --data DIR      where experiments.jsonl lives (default: tracker-data)
  --honor-keys    skip an entry whose Purrsist idempotency key was already logged.
                  Off by default, because most real servers have no such key.
  --slow SECONDS  sleep inside log_experiment, to make crash tests hit the call

Standard library only. MCP over stdio is JSON-RPC 2.0, one JSON object per line:
stdout carries protocol messages only, anything else goes to stderr.
"""
import argparse
import json
import os
import sys
import time

SUPPORTED_VERSIONS = ["2025-06-18", "2025-03-26", "2024-11-05"]
KEY_META = "dev.amritap.purrsist/idempotencyKey"

TOOLS = [
    {
        "name": "log_experiment",
        "description": "Record one experiment run (its parameters and one metric) in the tracker.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "name": {"type": "string", "description": "Experiment name"},
                "params": {"type": "string", "description": "Parameters, e.g. 'lr=0.003, seed=1'"},
                "metric": {"type": "string", "description": "Metric name, e.g. val_acc"},
                "value": {"type": "number", "description": "Metric value"},
            },
            "required": ["name", "params", "metric", "value"],
        },
        "annotations": {"readOnlyHint": False, "destructiveHint": False, "idempotentHint": False},
    },
    {
        "name": "list_experiments",
        "description": "List every logged run, best first.",
        "inputSchema": {"type": "object", "properties": {}},
        "annotations": {"readOnlyHint": True},
    },
]


def send(message):
    sys.stdout.write(json.dumps(message) + "\n")
    sys.stdout.flush()


def text_result(text, structured=None, is_error=False):
    result = {"content": [{"type": "text", "text": text}], "isError": is_error}
    if structured is not None:
        result["structuredContent"] = structured
    return result


class Tracker:
    def __init__(self, data_dir, honor_keys, slow):
        os.makedirs(data_dir, exist_ok=True)
        self.path = os.path.join(data_dir, "experiments.jsonl")
        self.honor_keys = honor_keys
        self.slow = slow

    def entries(self):
        if not os.path.exists(self.path):
            return []
        with open(self.path, encoding="utf-8") as f:
            return [json.loads(line) for line in f if line.strip()]

    def log(self, args, key):
        missing = [k for k in ("name", "params", "metric", "value") if k not in args]
        if missing or not isinstance(args.get("value"), (int, float)):
            return text_result("log_experiment needs name, params, metric and a numeric value", is_error=True)
        if self.honor_keys and key:
            for entry in self.entries():
                if entry.get("key") == key:
                    return text_result("Already logged as #%d" % entry["id"], {"id": entry["id"], "duplicate": True})
        if self.slow:
            time.sleep(self.slow)
        entry = {"id": len(self.entries()) + 1, "name": args["name"], "params": args["params"],
                 "metric": args["metric"], "value": args["value"], "key": key}
        with open(self.path, "a", encoding="utf-8") as f:
            f.write(json.dumps(entry) + "\n")
            f.flush()
            os.fsync(f.fileno())
        return text_result("Logged as #%d" % entry["id"], {"id": entry["id"], "duplicate": False})

    def list(self):
        entries = sorted(self.entries(), key=lambda e: -e["value"])
        lines = ["#%d %s: %s = %s" % (e["id"], e["params"], e["metric"], e["value"]) for e in entries]
        return text_result("\n".join(lines) if lines else "", {"experiments": entries})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--data", default="tracker-data")
    parser.add_argument("--honor-keys", action="store_true")
    parser.add_argument("--slow", type=float, default=float(os.environ.get("TRACKER_SLOW", "0")))
    opts = parser.parse_args()
    tracker = Tracker(opts.data, opts.honor_keys, opts.slow)

    for line in sys.stdin:
        if not line.strip():
            continue
        msg = json.loads(line)
        method, msg_id = msg.get("method"), msg.get("id")
        if msg_id is None:
            continue  # a notification (initialized, cancelled): nothing to answer
        params = msg.get("params") or {}
        if method == "initialize":
            asked = params.get("protocolVersion")
            version = asked if asked in SUPPORTED_VERSIONS else SUPPORTED_VERSIONS[0]
            send({"jsonrpc": "2.0", "id": msg_id, "result": {
                "protocolVersion": version,
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "toy-tracker", "version": "1.0"}}})
        elif method == "ping":
            send({"jsonrpc": "2.0", "id": msg_id, "result": {}})
        elif method == "tools/list":
            send({"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            name = params.get("name")
            args = params.get("arguments") or {}
            key = (params.get("_meta") or {}).get(KEY_META)
            if name == "log_experiment":
                result = tracker.log(args, key)
            elif name == "list_experiments":
                result = tracker.list()
            else:
                send({"jsonrpc": "2.0", "id": msg_id,
                      "error": {"code": -32602, "message": "Unknown tool: %s" % name}})
                continue
            send({"jsonrpc": "2.0", "id": msg_id, "result": result})
        else:
            send({"jsonrpc": "2.0", "id": msg_id, "error": {"code": -32601, "message": "Method not found"}})


if __name__ == "__main__":
    main()
