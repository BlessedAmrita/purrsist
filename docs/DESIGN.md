# Purrsist: design

## The problem

An AI agent doing long work (a training sweep, reading 80 papers, a multi-day approval
flow) keeps its progress in memory. When the process dies (laptop sleeps, Colab
disconnects, out-of-memory, kill -9) the work is lost. Restarting from scratch:

- repeats finished work (hours of training, paid LLM calls);
- can repeat **side effects**: publish a report twice, send an email twice;
- can produce a different result, because an LLM won't answer the same way twice.

Purrsist makes every step durable, so a run resumes exactly where it stopped.

**None of this is new.** Durable execution is what Temporal and DBOS do for general
programs (record each step, replay the recorded results after a crash, keep the code
between steps deterministic), and LangGraph's checkpointers do it for agent graphs.
Write-ahead logs, idempotency keys and event sourcing are decades old. Purrsist is a small,
single-machine version for long AI agent jobs, built to be read, with its crash safety
measured rather than claimed (see RESULTS.md).

## The core idea in one picture

```
   worker process                                    disk
 ┌──────────────────┐   1. TOOL_INTENT  (fsync)   ┌──────────────┐
 │  fold(log) ──►   │ ──────────────────────────► │  steps.wal   │
 │  decide next     │   3. TOOL_RESULT  (fsync)   │  (append-    │
 │  action          │ ──────────────────────────► │   only)      │
 └───────┬──────────┘                             └──────────────┘
         │ 2. execute(tool, idempotency key)
         ▼
 ┌──────────────────┐   checks results/KEY.json first; writes it via tmp + rename
 │  tool            │ ─────────────────────────────────────────────────────────►
 └──────────────────┘
```

The worker never trusts memory. Each loop it rebuilds state from the log, takes one
action, writes it down, and repeats. Starting fresh and resuming after a crash are the
same code path.

## Decisions, and what was rejected

### 1. Our own write-ahead log file, not SQLite or Postgres
- **Chosen:** an append-only text file, one record per line, each with a CRC32 checksum.
- **Why:** the point of the project is to own the durability mechanics (ordering,
  fsync, torn writes, recovery) instead of trusting a database to do it invisibly.
  It also needs no setup, and you can read a run with `cat`.
- **Rejected:** SQLite/Postgres. They'd be more robust and queryable, but they hide
  the part this project exists to demonstrate.
- **Cost:** single machine only; no queries; the log grows without limit (see Limits).

### 2. Line format: `<crc32> <json>\n`
- **Why text:** readable and debuggable. Compact JSON never contains a raw newline,
  so the newline is a safe record separator.
- **Why a checksum:** a crash can leave a half-written last line, or a full-length
  line of garbage. The CRC detects both.
- **Rejected:** binary length-prefixed records. Smaller and faster, but unreadable,
  and the extra speed doesn't matter when each step takes seconds.

### 3. fsync after every record
- **Why:** `write()` only reaches the OS cache. Without `force(true)` a power cut can
  lose records the program believed were saved.
- **Measured cost:** run `purrsist bench --log`. On the build machine it was about 0.2 ms
  per record, versus 0.004 ms without fsync (about 50x slower). That doesn't matter here
  because one agent step takes seconds.
- **Rejected for now:** group commit (one fsync for several records). That's how
  databases go faster, at the cost of a small window of loss. It's not needed at this
  step rate, but it's the first thing to add for throughput.

### 4. Recovery rule: truncate a bad *last* line, refuse a bad *middle* line
- A crash can only damage the end of an append-only file. So a damaged final line is
  a torn write: cut it off and continue.
- Damage followed by valid records cannot come from a crash. It means disk failure,
  a manual edit or a bug, and guessing past it could replay the wrong history. So
  Purrsist refuses to start and reports the byte offset (`CorruptLogException`).
- Sequence numbers must go 1, 2, 3 with no gaps. Order comes from `seq`, never from
  timestamps, because clocks can jump.

### 5. State is a fold over the log (event sourcing)
- `RunState.fold(records)` is a pure function: no clock, no files, no randomness.
- **Why:** after a crash, folding the same log gives exactly the same state.
- **Rejected:** a separate "state.json" updated in place. It's a second source of truth
  that can disagree with the log after a crash between the two writes.
- **Cost:** the whole log is folded on every loop, which is O(n) per step and O(n²)
  per run. Fine for hundreds of steps. At scale, fold incrementally or snapshot.

### 6. Exactly-once is impossible, so: at-least-once + idempotency
- If the worker dies after a tool ran but before `TOOL_RESULT` was written, the log
  can't know whether the tool finished. So the tool runs again, with the **same
  idempotency key** (`runId:step:index`).
- Each tool checks "is this key already done?" first:
  - `run_script`: does `results/KEY.json` exist? If so, return it, marked `reused`.
  - `publish_report`: is KEY already in `published.jsonl`? If so, do nothing.
- Result: a script may *start* again if it was killed mid-run (its work was lost
  anyway), but a *finished* result is never redone and a side effect never repeats.

### 7. Atomic writes: temp file, fsync, rename, fsync the folder
- A reader sees the old file or the complete new one, never half of one.
- Each script attempt writes to its **own** temp file name. If an old worker was
  killed but its script kept running (an orphan), the orphan writes to a file nobody
  will ever rename into place, so it can't overwrite or publish anything.

### 8. Creating a run is atomic too *(found by the crash benchmark)*
- Originally `create` opened `steps.wal` and then appended `RUN_STARTED`. A kill in
  between left an empty log that could be neither resumed nor created again.
- Now `RUN_STARTED` is written to `steps.wal.creating` and renamed into place. A run
  either fully exists or doesn't exist. `purrsist run --run-id X` is safe to repeat: if
  the run exists with the same job, it continues.

### 9. One writer per file
- `steps.wal` is written only by the worker that holds `run.lock`.
- The dashboard and CLI write human decisions to `approvals.jsonl`; the worker copies
  each decision into its own log. Two processes appending to one file could
  interleave bytes.
- `approvals.jsonl` itself has two possible writers (dashboard, CLI), so appends to
  it take an exclusive OS file lock.

### 10. OS file lock, not a lock file
- `FileChannel.tryLock()` is released by the OS when the process dies, even on kill -9.
  A "locked" marker file would survive the crash and block the resume forever.
- The dashboard probes the lock to show whether a worker is active. The worker retries
  for 2 s, so a probe at the wrong moment can't make it fail.

### 11. LLM answers are logged and replayed, never re-asked
- `LLM_RESPONDED` stores the full answer, including the provider's raw content.
- **Why:** an LLM answers differently each time. If a resumed run asked again, the agent
  could take a different path from the one the log already describes.
- Gemini's raw reply is sent back unchanged in later requests, because thinking
  models attach signatures that must round-trip exactly.
- An LLM outage **pauses** the run (it stays resumable). It never fails it. "The provider
  was down" and "the task failed" are different facts.

### 12. Tool results distinguish "nothing" from "failed"
- `OK`, `OK_EMPTY`, `FAILED`, `TIMED_OUT`, `DENIED`.
- A training run that hit NaN loss is listed under "runs with no result", never as
  accuracy 0. It's the same rule as a clinical record telling "no allergies recorded"
  apart from "allergy service unavailable".

### 13. Safety boundaries
- The agent can only run **allow-listed scripts** with **declared, typed** parameters.
  It can't pass its own command or extra flags.
- Approvals are configured in the job file, not in Java, so they can't be forgotten in code.
- The job file is validated strictly: unknown keys are errors (a typo like `aproval:`
  would otherwise silently disable a safeguard). YAML is parsed with `SafeConstructor`.
- The job is snapshotted into `RUN_STARTED`, so editing the YAML mid-run changes nothing.
- Run IDs are pattern-checked because they become folder names (no `../`).
- The dashboard binds to localhost by default, needs a random token, compares it in
  constant time, sends a strict Content-Security-Policy, and inserts all run data with
  `textContent` (LLM output is untrusted).
- API keys come from environment variables, never the job file or the log.

### 14. A deterministic "scripted" LLM for tests
- Crash tests need hundreds of identical runs, so reports can be compared byte for byte.
  A real model is slow, costly and non-deterministic. `ScriptedSweepLlm` implements
  the same `LlmClient` interface and reads the history like a model would.

### 15. Two processes: worker and dashboard
- If the dashboard lived inside the worker, a crash would take down the screen you use
  to watch it. It uses the JDK's built-in HTTP server: five routes don't need a framework.

### 16. Cancelling: a request file, checked between steps
- `purrsist cancel` and the dashboard's Cancel button append to `control.jsonl`, never to the
  log (one writer per file, same as approvals). The worker checks it before every step and
  writes `RUN_CANCELLED` itself. Cancelled is final, like completed and failed.
- A long training run is not left to finish: the script tool waits in 250 ms slices and
  stops the script (and anything it started) as soon as a cancel appears.
- A call stopped by a cancel is **not** logged as a failed result. It was interrupted, not
  attempted and failed, and the log should say exactly that.

### 17. Orphaned scripts are stopped on resume
- `kill -9` on the worker leaves its Python script running. Every script's PID is now
  written to `children.jsonl` when it starts. A worker taking over a run (it holds the
  lock, so nothing else owns those scripts) stops any that are still alive, and the trace
  records how many.
- **Why the start time is recorded too:** the OS reuses PIDs. A PID alone could point at an
  unrelated process by the time we look. Purrsist only stops a process whose PID *and*
  start time both match.

### 18. Permanent failures are remembered, retryable ones are not
- A script that exits `2` (e.g. NaN loss) or writes no output will fail the same way
  again, so its failure is stored under the idempotency key (`KEY.failure`). After a
  crash it is reported again instead of spending hours re-training.
- Crashes and timeouts are deliberately **not** stored: those might succeed next time.

### 19. Resume from the dashboard
- The Resume button starts a separate worker process (same Java, same classpath) for a
  run that is unfinished and has no active worker. Useful when the laptop slept overnight
  and you're looking at your phone.
- The worker inherits the dashboard's environment, so `GEMINI_API_KEY` must be set where
  `purrsist serve` runs.

### 20. The dashboard's design
- Pixel art, warm monochrome, one accent colour (calico orange). Every visual means something:
  - The calico cat *is* the run: it leaps while running, sits while waiting for you, sleeps
    when interrupted or cancelled, and topples over when it fails.
  - Its position on the rooftops is progress, the kibble ahead is the tool calls still to
    do, and the can at the end is the report (opened once it is published).
  - It is skinny, normal or chunky as the run uses a third, two thirds or more of its step
    and token budget.
  - Orange is used only where something needs your eye: the budget, the best result, a
    step waiting for you.
- The name and logo: *purr + persist*. The logo is the universal "save" icon, a floppy disk,
  wearing a calico cat's face, because saving every step is the whole idea. It is a sprite like
  the cats, and is also the favicon and the README header.
- The dashboard explains itself: a Guide page (what it does, a five-step try-it, how to read
  the cat, safety) and a Commands window with copy buttons. First-time visitors see a small
  "New here?" box until they open the guide or hide it (remembered in the browser only).
- Sprites are strings, one character per pixel, kept in one file (`web/sprites.json`), with
  one sprite per pose and weight (`sit-0`, `sit-1`, `sit-2` ...). Drawn by hand rather than
  stretched in code: stretching a cat sideways made it longer, not chunkier.
- The web page draws them as SVG rectangles with `shape-rendering: crispEdges` (runs of one
  colour become one rectangle, so a cat is about 60 elements, not 300). `purrsist watch` draws
  the same file in a terminal with the half-block character ▀, whose top and bottom halves
  take the text and background colours: two pixels per character cell. A character is a
  whole pixel wide, so the terminal uses smaller "mini-" cats drawn for it. One sprite file,
  so the two views cannot drift apart.
- Pixel borders are drawn with four hard `box-shadow`s (notched corners, no `border-radius`);
  the scene's frame uses a stepped `clip-path`.
- Fonts (Press Start 2P, Pixelify Sans, VT323) are bundled under the SIL Open Font License
  and served by the dashboard itself, because the CSP allows nothing from other sites and
  the dashboard must work offline. Pixelify Sans' "fi" ligature is turned off: it draws a
  glyph that reads as "A".
- The scene is 200 pixels wide on a computer and 130 on a phone, so the cat stays readable.
- No inline styles or scripts (the Content-Security-Policy forbids them). The Markdown
  renderer only ever creates text nodes, because reports are written by an LLM.
- The README diagram (`docs/img/how-it-works.svg`) is generated by
  `docs/diagram/make_how_it_works.py` in the same style, with the fonts embedded so GitHub
  shows it correctly. Its tech glyphs are original pixel drawings, not official logos.

### 21. MCP tools: trust the job file, and ask when unsure
MCP (Model Context Protocol) is the standard way for agents to reach outside tools: an
MCP server lists its tools and runs them on request. Purrsist is an MCP client over the
stdio transport (JSON-RPC 2.0, one message per line, the server is a child process).
- **Allow-list per server**, like `run_script`: a server may offer tools you never meant
  the agent to have. Exposed as `server__tool` so names cannot clash.
- **Safety comes from the job file, not the server.** Servers can label tools
  `readOnlyHint` or `idempotentHint`, but the MCP spec says clients must not rely on these
  for safety, and the server can change between a crash and a resume. The job file is
  snapshotted into the log, so it cannot. `purrsist tools` shows the hints to help you decide.
- **The real problem: MCP has no idempotency key.** Purrsist's own tools check "is this key
  already done?" before acting, so repeating them after a crash is free. An MCP tool
  usually cannot. So for tools not marked safe, the runtime logs `TOOL_STARTED` just before
  the call. On resume, `TOOL_STARTED` with no outcome means nobody knows whether it ran.
  Purrsist does not guess: it asks "run it again?" through the normal approval path.
- **Why ask instead of choosing?** Without a key, no system can promise both "never twice"
  and "never missing" for a call cut off mid-flight. Repeating risks a duplicate; skipping
  risks a gap. Only someone who can look at the other system knows which happened. Asking
  keeps the decision with them, and the log records who decided.
- **Failures are sorted by "could it have run?"** Not sent (server would not start) or
  rejected (unknown tool, bad arguments): certainly did not run, safe to retry or report.
  Timed out or connection lost after sending: may have run, so not retried for unsafe tools.
- **Purrsist still passes its key** in the request's `_meta` field
  (`dev.amritap.purrsist/idempotencyKey`). A server that de-duplicates on it can be marked
  `honorsIdempotencyKey: true`, and then every crash recovers automatically with no gaps.
- **Server processes** are started lazily, once per worker, recorded like scripts (so an
  orphaned server is stopped on resume), and closed when the run stops.

### 22. One source of truth, and least privilege
- **What a run looks like is worked out once**, in `RunView` (state, progress, budget used,
  weight). The web page and `purrsist watch` only draw it, so they can never disagree.
- **The same goes for sprites** (`web/sprites.json`, used by the page, the terminal and the
  README pictures) and **the version** (only in `pom.xml`, read back from the jar's manifest).
- **Scripts and MCP servers do not get the LLM key** (`GEMINI_API_KEY`, or the variable
  an OpenAI-compatible job names in `apiKeyEnv`). They inherit your environment, so
  their own settings keep working, but Purrsist removes its own secret first (`ChildEnv`).
- **Every dashboard response** carries the same security headers from one place: a strict
  Content Security Policy that also forbids framing (no clickjacking on Approve), no
  Referer (the address holds the token), and nosniff. See SECURITY.md.

### 23. Your own agent loop: a Python library, not a server
A job file only fits agents Purrsist runs itself. Most people already have a loop: their
model, their prompts, their tools. The SDK (`sdk/python`) puts the same rules around that
loop, the way DBOS does for Python functions: `@workflow` on the loop, `@step` on each
model call and tool.
- **A library, not a server or a Java dependency.** It writes the run folder itself, in
  the format both runtimes follow (`docs/LOG_FORMAT.md`), so the Java dashboard and CLI
  show SDK runs without any connection between the two. Rejected: a Python client for a
  Java server (one more process to keep alive, the opposite of crash-safe and simple).
- **Standard library only.** Nothing to conflict with your project's packages.
- **Resume = run the script again.** The script is the only thing that can rebuild your
  Python objects, so Java never resumes an SDK run; it says "run your script again".
- **JSON only, never pickle.** Arguments and results must be JSON: the log stays
  readable by both languages and by people, and loading a log can never run code.
  The cost: model steps return plain dicts, not the provider's objects.
- **A step is identified by its position and its arguments.** On resume the N-th step call
  must have the same name and the same argument hash as the N-th recorded step, or the
  run stops with `WorkflowChanged` instead of handing back a result for different work.
  This is Temporal's determinism rule, checked rather than trusted.
- **A workflow is identified by its name and inputs**, like a DBOS workflow ID: an
  unfinished run with the same inputs is continued, a completed one returns its recorded
  result, other inputs ask you to finish or cancel the old run (or `PURRSIST_FRESH=1`).
  Without the "completed" rule, a kill right after the run completed (before the script
  printed anything) made the rerun start a new run and publish again; a crash test covers it.
- **Safe to repeat is the default; side effects say so.** `safe_to_repeat=False` logs
  `TOOL_STARTED` before running, as for MCP tools (21): if a crash hides whether it ran,
  it reruns only with `honors_key=True`, otherwise a person is asked.
- **Failures reach your code as `StepFailed`**, with the original type and message, so the
  agent can tell the model "that failed" and carry on. The failure is recorded only once
  your code moves past it: if the script dies instead, the step simply runs again.
- **POSIX record locks (`lockf`), not `flock`.** Java's `FileChannel.lock` takes `fcntl`
  record locks, so only `lockf` excludes it; `flock` locks would not see each other. A
  conformance test checks that each side sees the other's lock.
- **Two implementations, one spec, tested against each other.** CI builds the jar and runs
  Python tests that make Java read, approve and refuse Python runs, and the reverse.

## How it's tested

| What | How |
|---|---|
| Log recovery | Unit tests corrupt files by hand: torn tail, bad checksum, flipped bit in the middle, sequence gap |
| Each dangerous moment | `AgentRuntimeTest` crashes at 13 named points (after intent, after the tool ran but before its result, during approval, ...), resumes, and checks the report is identical and nothing ran twice |
| Random real crashes | `purrsist bench`: real worker processes killed with SIGKILL (with their scripts) at random times, up to 3 times per trial |
| The publish window | `purrsist bench --targeted`: every trial dies right after the report was published but before that was logged. Random kills almost never land in this few-millisecond window, so it gets its own deterministic test |
| MCP calls | `McpTest` runs the example tracker as a real MCP server: crash mid-call (asks, and "no" leaves no duplicate), crash before the call (runs it without asking), a server that honours the key (repeats safely), timeouts (not retried). `purrsist bench --mcp` does the same with random SIGKILLs |
| Python SDK | pytest: log, lock and JSONL unit tests; workflows; approvals; and SIGKILL crash tests at 27 named points (plus a crash during resume, and one after every single result) (`PURRSIST_CRASH_AT`) that count side effects in files outside the run folder |
| Both languages | `test_conformance.py` runs the real jar against Python-written runs and the reverse |
| SDK, random kills | `sdk/python/bench/crash_bench.py`: the same agent loop with and without the SDK, killed at a random moment and rerun |
| Baseline | `--naive` repeats the same trials but restarts from scratch after each kill, as a brand-new run. Without the log there's no stable step identity, so idempotency keys are lost as well |

## Limits
- **Single machine.** Scaling out would need leased runs across workers and a replicated log.
- **The log grows forever.** Long-lived runs would need snapshots plus truncation (compaction).
- **Whole-log fold per step** is O(n²) per run; fine at hundreds of steps.
- **External side effects** (a real API) need the *receiving* service to accept an
  idempotency key. Purrsist can only guarantee what it controls.
- **Orphaned scripts** are stopped when the run is resumed (see 17), not instantly. If you
  never resume, the orphan runs until it ends; its output still can't be published (see 7).
- **WSL:** inside WSL the dashboard listens on every address by default, because Windows
  browsers often cannot reach Linux's 127.0.0.1. With WSL's default (NAT) networking that is
  still only this computer; with "mirrored" networking it can be the local network, so the
  token is what protects it. `--host 127.0.0.1` restores the strict default.
- **MCP:** only the stdio transport (no Streamable HTTP yet), and only tools (no
  resources, prompts or sampling). The server's tool list is not snapshotted: if a server
  drops a tool between a crash and a resume, that call fails visibly.
- **Windows:** folder fsync is skipped; the rename relies on NTFS journaling.
- **Python SDK:** one step at a time per workflow (parallel steps would need a different
  step identity than "position"); one machine; step arguments and results are stored in
  plain text, so never pass secrets as arguments.
- **LLM providers checked live:** Gemini and Groq, through both runtimes. Ollama and
  OpenAI's own API use the same OpenAI-compatible client and are tested against a fake
  server only.
