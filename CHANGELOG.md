# Changelog

## 0.1.0 – first public release
- Write-ahead log (`steps.wal`): checksummed, fsynced records; torn last line repaired,
  damage in the middle refused. Run state rebuilt from the log, never stored.
- Resumable runs after a crash or `kill -9`; atomic run creation; one writer per file.
- Tool calls with idempotency keys; "run it again?" question when a crash leaves a call
  that is not safe to repeat uncertain.
- Approvals, cancel, budgets (steps, tokens, retries with backoff), remembered permanent
  failures, orphaned-script cleanup.
- LLMs: Gemini (function calling) and a scripted planner for demos and tests.
- MCP tools over stdio.
- Dashboard (`purrsist serve`, token, strict CSP, next free port if 7070 is busy),
  terminal view (`purrsist watch`), `purrsist init`, `purrsist demo`, `bin/purrsist`.
- Crash benchmark (`purrsist bench`).
- Security: scripts do not receive the LLM key; no framing, no referrer; `PURRSIST_TOKEN`.
- Run folder format written down in `docs/LOG_FORMAT.md`; `PURRSIST_RUNS_DIR` picks the
  runs folder.
