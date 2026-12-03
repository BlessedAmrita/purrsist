# Changelog

## 0.1.0 – first public release
- Write-ahead log (`steps.wal`): checksummed, fsynced records; torn last line repaired,
  damage in the middle refused. Run state rebuilt from the log, never stored.
- Resumable runs after a crash or `kill -9`; atomic run creation; one writer per file.
- Tool calls with idempotency keys; "run it again?" question when a crash leaves a call
  that is not safe to repeat uncertain.
- Approvals, cancel, budgets (steps, tokens, retries with backoff), remembered permanent
  failures, orphaned-script cleanup.
- LLMs: Gemini (function calling), any OpenAI-compatible server (`provider:
  openai-compatible`: Groq, Ollama, OpenAI), and a scripted planner for demos and tests.
  Honours `Retry-After` on rate limits.
- MCP tools over stdio.
- Dashboard (`purrsist serve`, token, strict CSP, next free port if 7070 is busy),
  terminal view (`purrsist watch`), `purrsist init`, `purrsist demo`, `bin/purrsist`.
- Crash benchmark (`purrsist bench`).
- Security: scripts do not receive the LLM key; no framing, no referrer; `PURRSIST_TOKEN`.
- Run folder format written down in `docs/LOG_FORMAT.md`; `PURRSIST_RUNS_DIR` picks the
  runs folder.
- Python SDK (`sdk/python`, install from GitHub): `@workflow` and `@step` around your own
  agent loop, sync and async, standard library only. Rerunning the script resumes; a
  completed run with the same inputs returns its recorded result; `PURRSIST_FRESH=1`
  starts over. Retries, `Permanent`, approvals, "run it again?" for steps not safe to
  repeat, `step_key()` for services that honour keys, step budget, cancel.
  `python -m purrsist list|status|approve|deny|cancel`. Java's dashboard and CLI show
  SDK runs.
- Examples with the SDK for Gemini, Groq and Ollama, and a crash demo with no key.
- Python SDK crash tests (SIGKILL), cross-language conformance tests, and an SDK crash
  benchmark (`sdk/python/bench`).
- Release workflow: a `v*` tag attaches `purrsist.jar` to the GitHub release.
