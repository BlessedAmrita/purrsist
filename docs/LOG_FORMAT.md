# Purrsist run folder format

This is the one spec that the Java runtime (`purrsist.jar`) and the Python SDK
(`sdk/python`) both follow. The run folder *is* the protocol: anything that writes
these files correctly can be watched, approved and cancelled by every Purrsist tool.
If the code and this file disagree, that is a bug in one of them.

## Folder layout

```
<runs dir>/<run id>/
  steps.wal          the write-ahead log. Exactly one writer: the process holding run.lock
  run.lock           an OS lock held by that writer while the run is active
  approvals.jsonl    people's approve/deny decisions (dashboard, CLIs)
  control.jsonl      people's requests to the run, today only "cancel"
  steps.wal.creating a run being created (see "Creating a run"); readers ignore it
```

Java runs also have `executions.jsonl`, `children.jsonl`, `results/`, `logs/` and
`worker.log`. Those are private to the Java runtime and not part of this spec.

**Runs dir:** `--runs-dir DIR` (Java CLI) if given, else the environment variable
`PURRSIST_RUNS_DIR` if set and not blank, else `./runs` (relative to the current folder).

**Run id:** must match `[A-Za-z0-9][A-Za-z0-9._-]{0,80}` and must not contain `..`,
because it becomes a folder name. New ids look like `run-20261203-142501-9f3a`
(`run-`, local date and time, 4 random hex digits).

A folder is a run only if it contains `steps.wal`.

## steps.wal

UTF-8, append-only, one record per line:

```
<crc32> <json>\n
```

- `<crc32>`: the CRC-32 (IEEE 802.3, the one in `java.util.zip.CRC32` and Python's
  `zlib.crc32`) of the JSON bytes exactly as written, as 8 hexadecimal digits.
  Writers use lowercase; readers accept either case.
- one space;
- `<json>`: a JSON object on one line, no line breaks inside. Writers use compact
  separators. Numbers must be finite: no `NaN` or `Infinity`.
- `\n`, then the writer fsyncs the file before it counts the record as written.

### Record envelope

```json
{"v":1,"seq":7,"type":"TOOL_RESULT","at":1764770701123,"data":{...}}
```

| field  | meaning |
|--------|---------|
| `v`    | format version, always `1`. Any other value makes the line invalid. |
| `seq`  | 1, 2, 3, ... with no gaps. Order comes from `seq`, never from `at`. |
| `type` | one of the record types below. An unknown type makes the line invalid. |
| `at`   | wall-clock milliseconds since 1970, for people only. |
| `data` | a JSON object with the record's fields. |

### Reading and recovery

A line is **valid** if it ends with `\n`, is at least 10 bytes before the newline,
has a space at byte 8, the first 8 bytes are hex digits equal to the CRC-32 of the rest
(the JSON), the JSON parses to an object, and the envelope rules above hold.

Read the lines in order:

1. A valid line whose `seq` is not exactly one more than the previous (or `1` for the
   first) is **corruption**: stop with an error.
2. An invalid line, or a final line without `\n`, is tolerated **only if no valid line
   follows it**. That is a torn write from a crash.
3. An invalid line followed by a valid line is **corruption**: stop with an error.
   Never skip it: silently losing a record in the middle could mean repeating a side
   effect.

Before appending, the writer truncates the file to the end of the last valid line and
fsyncs. Readers that are not the writer (dashboard, `status`) never modify the file.

### Creating a run

The first record (`RUN_STARTED`) is written to `steps.wal.creating`, fsynced, renamed
to `steps.wal`, and then the folder is fsynced. This is done while holding `run.lock`.
A crash during creation therefore leaves either no run or a complete one.

### Record types

Shared by both runtimes. Fields marked *(Java)* are only written by `job.yaml` runs,
*(SDK)* only by SDK runs.

| type | data |
|------|------|
| `RUN_STARTED` | `runId`, `baseDir`; *(Java)* `job`: the job snapshot; *(SDK)* see below |
| `RUN_RESUMED` | `afterSeq`: last seq before this resume; `orphansStopped` (int, SDK writes 0) |
| `LLM_REQUESTED` | *(Java)* `step` |
| `LLM_RESPONDED` | *(Java)* `step`, `toolCalls` [{`name`,`args`}], `text`, `raw`, `tokens` |
| `TOOL_INTENT` | `key`, `step`, `index`, `tool`, `args`; *(SDK)* `argsSha256`, `argsTruncated`, `flags` |
| `TOOL_STARTED` | `key`, `attempt` |
| `APPROVAL_REQUESTED` | `key`, `tool`, `args`; for a repeat question also `repeat: true`, `approvalKey` |
| `APPROVAL_GRANTED` / `APPROVAL_DENIED` | `key`; `repeat: true` for a repeat question |
| `TOOL_ATTEMPT_FAILED` | `key`, `attempt`, `status`, `reason`; *(SDK)* `errorType`, `raised` |
| `TOOL_RESULT` | `key`, `status`, `output`, `reason` (optional), `reused`; *(SDK)* `errorType`, `permanent` |
| `RUN_COMPLETED` | `text`; *(SDK)* `output`: the workflow's return value |
| `RUN_FAILED` | `reason` |
| `RUN_CANCELLED` | `reason`, `by` |

`status` is one of `OK`, `OK_EMPTY`, `FAILED`, `TIMED_OUT`, `DENIED`. The SDK uses
`OK`, `FAILED` and `DENIED`.

**The tool-call ordering rule** (both runtimes): `TOOL_INTENT`, then the approval
records if the call needs approval, then `TOOL_STARTED` if the call is not safe to
repeat, then the call itself, then `TOOL_RESULT`. If the log ends after `TOOL_STARTED`
with no `TOOL_ATTEMPT_FAILED` or `TOOL_RESULT` after it, nobody knows whether the call
happened. Unless the call is known to honour its idempotency key, a person is asked
`APPROVAL_REQUESTED` with `repeat: true` and `approvalKey` = `<key>~repeat<N>`, where N
is the number of `TOOL_STARTED` records for that key.

### SDK runs

`RUN_STARTED` of an SDK run:

```json
{"runId":"run-20261203-142501-9f3a","source":"sdk","workflow":"lr-sweep",
 "inputs":{"args":["find the best learning rate"],"kwargs":{}},
 "budgets":{"maxSteps":50},"baseDir":"/home/me/project",
 "sdk":{"lang":"python","version":"0.1.0","entry":"agent.py"}}
```

A run without `source`, or with `"source":"job"`, is a `job.yaml` run.

In an SDK run each step is one tool call. The N-th step call (0-based) writes
`TOOL_INTENT` with `step` = N, `index` = 0 and `key` = `<runId>:<N>:0`. There are no
`LLM_*` records: a model call is just a step. A step is finished once it has a
`TOOL_RESULT`.

- `tool`: the step's name (the Python function's qualified name unless given).
- `args`: the step's arguments as an object, parameter name to value. If the compact
  JSON of `args` is longer than 65536 bytes, `args` is replaced by
  `{"truncated":true,"preview":"<first 2000 characters>"}` and `argsTruncated` is `true`.
- `argsSha256`: SHA-256 (hex) of the arguments serialized as compact JSON with **sorted
  keys**, always present. A resumed workflow must call the same step names with the
  same `argsSha256`, in the same order.
- `flags`: `{"safeToRepeat":bool,"honorsKey":bool,"needsApproval":bool}`, for display.

A step that fails all its attempts is handed to the workflow as an error and logged as
`TOOL_ATTEMPT_FAILED` with `"raised": true`. Its `TOOL_RESULT` (`FAILED`) is written only
when the workflow continues past it (before the next `TOOL_INTENT` or
`RUN_COMPLETED`). If the log ends at a raised failure, the next run starts that step
again. A step that raised `purrsist.Permanent` gets `TOOL_RESULT` straight away with
`permanent: true`, and is never run again.

`TOOL_RESULT.output` holds the step's full return value. It is never shortened,
because replay depends on it.

#### Which run a workflow call uses

A workflow is identified by its name and its inputs (as DBOS identifies a workflow by its
ID). When a workflow is called, and `PURRSIST_FRESH` is not `1`:

"Newest" means the latest `RUN_STARTED.at`, then the larger run id.

1. If the newest unfinished run (no final record), of any source, whose name equals the
   workflow's name exists: if it is not an SDK run, the call is refused. If its
   `control.jsonl` holds a cancel request, `RUN_CANCELLED` is appended and the search
   starts again. Otherwise it is continued if its `inputs` are equal, and refused if not.
2. Otherwise, if the newest finished SDK run of that workflow with equal `inputs` ended
   with `RUN_COMPLETED`, its `output` is returned and nothing is written.
3. Otherwise a new run is created.

`inputs` are compared as JSON values. `PURRSIST_FRESH=1` always creates a new run.

## approvals.jsonl and control.jsonl

One JSON object per line, UTF-8, `\n` after each. Several processes may append, so an
append takes an exclusive OS lock on the file, truncates a torn last line (one without
`\n`), writes the line and fsyncs. Readers ignore a final line without `\n` and treat
any other unreadable line as corruption.

```json
{"key":"run-…:3:0","decision":"approve","by":"cli","at":1764770701123}
{"action":"cancel","by":"dashboard","reason":"Cancelled by a person","at":1764770701123}
```

`decision` is `approve` or `deny`. The **first** decision for a key wins. The run's
writer copies decisions and cancel requests into `steps.wal`; nobody else writes there.

## run.lock

An exclusive POSIX record lock (`fcntl` `F_SETLK`) on the whole file: Java's
`FileChannel.tryLock()` on Linux and macOS, Python's `fcntl.lockf`. Not `flock`: on
Linux, `flock` and `fcntl` locks do not see each other. The OS releases it when the
process dies, even after `kill -9`. Probing (try to lock, release at once) tells whether
a writer is active. A POSIX lock also disappears when its process closes *any*
descriptor of that file, so a process must not open `run.lock` again while holding it.

## Deliberate crashes for testing

`PURRSIST_CRASH_AT=EVENT:N` makes a process kill itself the N-th time EVENT happens:
EVENT is a record type (die right after appending it) or `TOOL_EXEC` (die after a call
ran, before its result was logged). Both runtimes support it.
