# Changelog

## 0.7.1
- `serve` uses the next free port when 7070 is busy (unless you chose `--port`).

## 0.7.0
- New name: Purrsist (was Ledger), pixel logo.
- `purrsist init` makes a job folder you can run straight away; `bin/purrsist` launcher.
- Dashboard: Guide page, Commands window, "New here?" box; works from Windows inside WSL.
- `purrsist watch`: the dashboard in the terminal.
- MCP tools, with "run it again?" when a crash leaves a call uncertain.
- Security: no framing, no referrer, scripts no longer receive the Gemini key, `PURRSIST_TOKEN`.

## 0.2.0
- Cancel, orphaned-script cleanup, remembered permanent failures, `demo`, pixel dashboard.

## 0.1.0
- Write-ahead log, resumable runs, approvals, budgets, Gemini client, crash benchmark.
