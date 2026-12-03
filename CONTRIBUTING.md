# Contributing

Thanks for helping. The short version:

```bash
mvn verify                     # build + all tests (needs Java 21, Maven, Python 3)
java -jar target/purrsist.jar bench --trials 20   # crash test, should report 0 duplicates
```

## Where things are

| Folder | What |
|---|---|
| `src/main/java/.../internal/log` | The write-ahead log: CRC lines, fsync, recovery |
| `src/main/java/.../internal/runtime` | The loop: fold the log, take one step, log it |
| `src/main/java/.../tools` | Built-in tools and MCP (`tools/mcp`) |
| `src/main/java/.../llm` | Gemini client and the scripted planner |
| `src/main/java/.../web`, `src/main/resources/web` | Dashboard server and page (plain JS) |
| `src/main/java/.../tui` | `purrsist watch` |
| `src/main/java/.../cli` | Commands |
| `docs/DESIGN.md` | Why each decision was made. Read it before changing the log or the loop |

## Rules that keep it safe

- **Log before acting.** Any new side effect follows the order in DESIGN.md: intent, then
  (approval), then the action with its idempotency key, then the result.
- **One writer per file.** The worker is the only writer of `steps.wal`.
- **No inline scripts or styles** in the page (the Content Security Policy blocks them), and
  run data is only ever inserted with `textContent`.
- Every new behaviour gets a test; crash-related ones use the crash hooks in `AgentRuntimeTest`.
- Every source file starts with `// SPDX-License-Identifier: Apache-2.0`.

## Changing the pictures

The README pictures are drawn by `docs/diagram/*.py` from the same sprites as the dashboard
(`src/main/resources/web/sprites.json`). Edit the script, then run it from the repo root.

Please open an issue before large changes.
