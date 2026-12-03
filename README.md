<p align="center"><img src="docs/img/logo.svg" width="104" alt="Purrsist logo: a floppy disk with a calico cat face"></p>

<h1 align="center">purrsist</h1>

<p align="center"><b>Crash-safe runs for long AI agent jobs.</b><br>
Kill it anytime: it lands on its feet.</p>

<p align="center"><img src="docs/img/features.svg" width="100%" alt="What Purrsist does: crash-safe, never twice, you approve, MCP tools, see it anywhere, crash-tested"></p>

An agent running a long job (an overnight training sweep, a batch of experiments) keeps its
progress in memory. If the laptop sleeps or the process dies, restarting repeats finished
work, pays for the same LLM calls again, and can repeat things that must happen once.
Purrsist writes every step to disk *before* doing it (*purr + persist*), so
`purrsist resume` carries on from the last finished step.

<p><img src="docs/img/desktop-running.png" width="100%" alt="Dashboard: a run in progress, shown as a calico cat crossing rooftops"></p>

## Two ways to use Purrsist

Both write the same run folder, so the dashboard, `status`, `approve` and `cancel` work
on either.

**A. Your own agent loop, in Python.** You keep your code, your LLM and your prompts.

1. Install the SDK (standard library only, Python 3.10+). Install it from GitHub: the
   `purrsist` name on PyPI belongs to an unrelated package.
   ```bash
   pip install "git+https://github.com/BlessedAmrita/purrsist#subdirectory=sdk/python"
   ```
2. Mark the model call and each tool as a step, and the loop as a workflow:
   ```python
   import purrsist

   @purrsist.step(retries=3)                                  # safe to repeat
   def ask_model(messages: list[dict]) -> dict: ...           # return plain dicts, not SDK objects

   @purrsist.step(safe_to_repeat=False, needs_approval=True)  # waits for your yes
   def publish(report: str) -> str: ...

   @purrsist.workflow("my-agent")
   def main(goal: str) -> str: ...                            # your loop, calling the steps
   ```
3. Run `python agent.py`. If it dies, run the **same command** again: finished steps
   return their recorded results, and it carries on.
4. Approve waiting steps with `python -m purrsist approve <run-id>`, or in the dashboard.

<p><img src="docs/img/desktop-sdk-run.png" width="100%" alt="Dashboard showing a Python SDK run of a Gemini agent, waiting for approval to publish its report"></p>

Try it with no key: `python examples/sdk/crash_demo.py`, twice. Real agents for Gemini,
Groq and Ollama are in [examples/sdk](examples/sdk); details in
[sdk/python](sdk/python/README.md).

**B. A job file, no code.** Purrsist's own agent runs your training scripts.

1. Build it (see [Install](#install)).
2. `purrsist init my-sweep`, then edit `my-sweep/job.yaml` and `train.py`.
3. `purrsist run my-sweep/job.yaml`. It stops before publishing and waits for you:
   `purrsist approve <run-id>`, or the dashboard. If it dies: `purrsist resume --all`.

<p><img src="docs/img/how-it-works.svg" width="100%" alt="How Purrsist works: two ways in, a job.yaml run by the Java worker or your own Python script with the SDK. Both write steps to the same run folder on disk, fsynced before acting; the worker asks the LLM (Gemini, Groq or Ollama), runs your scripts and MCP tools with idempotency keys, and waits for your approval on risky steps; the dashboard reads the run folder and writes approvals and cancels to their own files."></p>

## Install

Needs Java 21, Maven and Python 3.

```bash
git clone <this repo> purrsist && cd purrsist
mvn package                                    # builds target/purrsist.jar, runs the tests
chmod +x bin/purrsist
mkdir -p ~/.local/bin && ln -sf "$PWD/bin/purrsist" ~/.local/bin/purrsist
```

The last line makes `purrsist` a command (`~/.local/bin` is on the PATH on Ubuntu and most
Linux systems; open a new terminal). Without it, use `java -jar target/purrsist.jar`.

## Quick start

```bash
purrsist demo      # a run crashes on purpose and recovers, with commentary (1 min)
purrsist serve     # prints a dashboard link; open it in your browser
```

## Use it for your own work (job file)

```bash
purrsist init my-sweep             # makes my-sweep/job.yaml and my-sweep/train.py
purrsist run my-sweep/job.yaml     # runs as-is, no API key needed
```

Then:

1. **Put your code in `train()`** in `train.py`. The rest of the file already follows the
   contract: parameters arrive as `--name value`, the result is one JSON object written to
   `--out`, exit `0` for success and `2` for "failed, don't retry" (anything else is retried).
2. **Edit `job.yaml`:** the goal, your script's parameters and their types, the grid to try,
   which steps need your approval, and budgets.
3. **Optional, let a real model plan it:** switch `llm` to Gemini (the file shows how) and
   `export GEMINI_API_KEY=...` first, or to any OpenAI-compatible server such as Groq or
   Ollama ([examples/sweep](examples/sweep)). The key is never stored in the job file or the log.
4. **Optional, outside tools:** add MCP servers (see below).

If anything stops it, `purrsist resume --all` continues every unfinished run, reusing
finished steps. [examples/cnn-sweep](examples/cnn-sweep) shows an adapter for an existing
PyTorch training script.

The agent can only run scripts listed in the job file, with the declared, typed
parameters. It can't pass its own commands or flags. Your scripts never receive the
LLM key.

## Watch your runs

| Where | How |
|---|---|
| **Browser** | `purrsist serve`, open the printed link. The **Guide** page and **Commands** button explain everything |
| **Phone** | Same Wi-Fi: `purrsist serve --host 0.0.0.0`, open the "Phone" link it prints |
| **Terminal** | `purrsist watch <run-id>` (or `purrsist watch` for every run) |
| **Plain text** | `purrsist status`, `purrsist trace <run-id>` |

<p>
  <img src="docs/img/phone-runs.png" width="32%" alt="Runs on a phone">
  <img src="docs/img/phone-approval.png" width="32%" alt="A step waiting for approval on a phone">
  <img src="docs/img/terminal-watch.png" width="34%" alt="purrsist watch in a terminal">
</p>

<p><img src="docs/img/desktop-results.png" width="100%" alt="A finished run: ranked results and the rendered report"></p>

The cat *is* the run: it **leaps** while running (its place on the rooftops is progress),
**sits** when it needs you, **sleeps** when stopped, and **topples** when it failed. It gets
**chunkier** as it eats its step and token budget. Kibble is the work left; the can is the
report.

**On your phone.** Your phone and computer must be on the same Wi-Fi. The link carries a
token; anyone with it can approve steps, so keep it private. To keep one link you can
bookmark, set your own token: `PURRSIST_TOKEN=some-long-secret-value purrsist serve --host 0.0.0.0`.
From outside your network, use an SSH tunnel or a private network such as Tailscale; never
expose the dashboard to the internet (it has no HTTPS).

**Using WSL (Linux on Windows)?** `purrsist serve` already listens so that your Windows
browser can open it. A phone is harder: WSL's default "NAT" networking hides Linux from the
rest of your Wi-Fi. Windows 11 can switch WSL to "mirrored" networking, which makes it reachable
from your local network: put `networkingMode=mirrored` under `[wsl2]` in `%UserProfile%\.wslconfig`, run
`wsl --shutdown`, and allow inbound connections in the Hyper-V firewall (see
[Microsoft's WSL networking guide](https://learn.microsoft.com/windows/wsl/networking)).

## How it works

The picture under [Two ways](#two-ways-to-use-purrsist) shows which technology does which
job. In code, the loop is (the Python SDK does the same around each `@step`):

```
for every tool call:
  1. log TOOL_INTENT                 fsync
  2. if the job requires it: log APPROVAL_REQUESTED, wait for a person, log the decision
  3. tool.execute(idempotencyKey)    the tool first checks "is this key already done?"
                                     (tools that can't check, like most MCP tools:
                                      log TOOL_STARTED first; if a crash leaves it
                                      unfinished, ask a person before running it again)
  4. log TOOL_RESULT                 fsync
  5. only now does the agent see the result
```

State is rebuilt from the log on every step, so starting fresh and resuming are the same
code path. The dangerous window is between 3 and 4: after a crash there, the tool runs
again with the same key, finds its finished result, and reuses it. Every decision, the
alternatives rejected, and the known limits are in [docs/DESIGN.md](docs/DESIGN.md).

## Results

Each trial runs a sweep of 8 training runs, then summarizes and publishes a report. The
worker *and* its training script are killed with `SIGKILL` (`kill -9`) at random moments,
up to 3 times per trial, and then the run is finished. The baseline does what most agent
scripts do: restart from scratch.

| 200 trials each | Purrsist | Restart from scratch |
|---|---:|---:|
| Random SIGKILLs | 501 | 510 |
| Runs completed | 200 / 200 | 200 / 200 |
| Report published more than once | **0** | 7 |
| Report differs from a run that never crashed | **0** | 0 |
| Extra training runs per kill | **0.40** | 4.00 |
| Extra LLM calls per kill | **0.01** | 0.93 |

Random kills rarely land in the few milliseconds right after publishing, so that moment
gets its own test (`--targeted`). Every trial dies exactly there:

| 30 trials each, crash right after publishing | Purrsist | Restart from scratch |
|---|---:|---:|
| Report published twice | **0 / 30** | 30 / 30 |
| Extra training runs | **0** | 240 |

With an MCP tool in the loop (every successful run logged to an experiment tracker served
over MCP, same random kills):

| Tracker entries, 6 per trial | Purrsist, tracker has no key | Purrsist, tracker honours the key | Restart from scratch |
|---|---:|---:|---:|
| Trials / SIGKILLs | 100 / 269 | 50 / 121 | 50 / 119 |
| Duplicate entries | **0** | **0** | 85 (in 21 trials) |
| Missing entries | 30 of 600 | **0** | 0 |

Without a key, nobody can promise both "never twice" and "never missing" for a call cut
off mid-flight. Purrsist asks whether to repeat; in this test the answer was always "no", so
the cost shows up as a few missing entries instead of duplicates. A server that
de-duplicates on Purrsist's key gets both.

Purrsist's extra training runs are runs that were *in progress* when killed; that work was
lost anyway. A *finished* run is never repeated. The cost of safety is about 0.2 ms per
log record (an fsync), against agent steps that take seconds.

The Python SDK, same idea: an agent loop (12 model calls, 5 trainings, 5 tracker rows, one
publish) killed with `SIGKILL` at a random moment, then started again with the same command:

| 100 trials each | With Purrsist | Same loop, no Purrsist |
|---|---:|---:|
| Every side effect exactly once | **100 / 100** | 26 / 100 |
| Duplicate tracker rows | **0** | 195 |
| Duplicate publishes | **0** | 4 |
| Extra model calls per kill | **0.43** | 5.09 |
| Extra training runs per kill | **0.34** | 2.59 |

Full output: [docs/RESULTS.md](docs/RESULTS.md).

## Use MCP tools

MCP (Model Context Protocol) is the standard way for agents to call outside tools. Purrsist
talks to MCP servers over stdio. The example job logs every training run to a small
experiment tracker served over MCP:

```bash
java -jar target/purrsist.jar tools examples/mcp-tracker/mcp-sweep.yaml   # what the server offers
java -jar target/purrsist.jar run examples/mcp-tracker/mcp-sweep.yaml
```

```yaml
tools:
  mcp:
    servers:
      tracker:
        command: [python3, tracker_server.py, --data, tracker-data]
        tools: [log_experiment, list_experiments]   # allow-list; the agent sees tracker__log_experiment
        safeToRepeat: [list_experiments]             # reading twice is harmless
        honorsIdempotencyKey: false                  # true if the server de-duplicates on Purrsist's key
```

What happens when a crash hits during an MCP call:

| The tool is... | After the crash, Purrsist... |
|---|---|
| listed in `safeToRepeat`, or its server honours the key | calls it again automatically |
| anything else | asks you on the dashboard: "this may have run, run it again?" |
| interrupted before the call started | calls it, because it certainly did not run |

<p><img src="docs/img/phone-mcp-repeat.png" width="49%" alt="The dashboard asking whether to run an interrupted MCP call again"></p>

The same works for any stdio MCP server, such as MathWorks' MATLAB MCP Core Server: point
`command` at its binary, run `purrsist tools` to see its tool names, and allow the ones you
want. (Not tested here; it needs a MATLAB licence.)

## Commands

| Command (`purrsist` = `bin/purrsist` or `java -jar target/purrsist.jar`) | What it does |
|---|---|
| `purrsist init <folder>` | Start your own job: a job file and a script template |
| `purrsist demo` | One-minute guided crash and recovery |
| `purrsist run <job.yaml> [--run-id ID] [--no-wait]` | Start a run (repeating it with the same id and job continues it) |
| `purrsist resume <id>` / `resume --all` | Continue stopped runs |
| `purrsist status` | List runs, including interrupted ones |
| `purrsist trace <id>` | Readable timeline of a run |
| `purrsist approve <id> [key] [--deny]` | Decide a waiting step |
| `purrsist cancel <id>` | Stop a run for good |
| `purrsist watch [<run-id>] [--once]` | The dashboard in the terminal (set `NO_COLOR=1` for plain text) |
| `purrsist tools <job.yaml>` | List what the job's MCP servers offer, and which are allowed |
| `purrsist serve [--host H] [--port P]` | Dashboard on port 7070, or the next free one (token required; `PURRSIST_TOKEN` keeps one link) |
| `purrsist version` | Print the version |
| `purrsist bench [--trials N] [--naive] [--targeted]` | Crash benchmark |
| `purrsist bench --mcp [--mcp-keys] [--naive]` | Crash benchmark with an MCP tracker in the loop |
| `purrsist bench --log` | Cost of fsync on your disk |

Exit codes: 0 completed, 1 failed or error, 2 bad usage, 3 waiting for approval, 4 cancelled.

Without Java, `python -m purrsist list | status [id] | approve <id> | deny <id> | cancel <id>`
does the same for any run folder (SDK or job file).

## Project layout

```
src/main/java/dev/amritap/purrsist/
  spi/                Tool and LlmClient interfaces (the plug-in points)
  internal/log/       StepLog (the WAL), JsonlFile, RunLock
  internal/runtime/   AgentRuntime (the loop), RunState (fold), Approvals, Control,
                      OrphanReaper, CrashPoints, RunView
  internal/           AtomicFiles, Json, Text, Version, ChildEnv, WorkerProcess
  tools/              run_script, summarize_results, publish_report
  tools/mcp/          MCP client (stdio JSON-RPC), MCP tools, server config
  llm/                GeminiClient, ScriptedSweepLlm
  job/                Job file loading and validation
  web/                Dashboard server (+ resources/web: one page, plain JS, pixel fonts, sprites.json)
  tui/                The terminal view (purrsist watch)
  bench/              CrashTester
  cli/                Main, Demo, Init
sdk/python/           the Python SDK (src/purrsist), its tests and crash benchmark (bench/)
docs/                 DESIGN.md, LOG_FORMAT.md (the run folder, for both runtimes), RESULTS.md,
                      img/, diagram/ (draws the README pictures)
bin/purrsist          launcher: link it into ~/.local/bin to type `purrsist`
examples/             toy sweep, Gemini/Groq/Ollama sweeps, MCP tracker, a PyTorch adapter,
                      sdk/ (agent loops with the Python SDK)
```

## More

[docs/DESIGN.md](docs/DESIGN.md) (every decision and why) ·
[docs/RESULTS.md](docs/RESULTS.md) (full benchmark output) ·
[CONTRIBUTING.md](CONTRIBUTING.md) · [SECURITY.md](SECURITY.md) · [CHANGELOG.md](CHANGELOG.md)

## Limits

Single machine; the log grows without compaction; external services need to accept
idempotency keys for exactly-once effects beyond Purrsist's own tools; MCP over stdio only.
The Python SDK runs one step at a time (no parallel steps), and step arguments and
results are stored in plain text in the run folder. Details in
[docs/DESIGN.md](docs/DESIGN.md#limits).

## License

Apache 2.0
The bundled fonts (Press Start 2P, Pixelify Sans, VT323) are under the SIL Open Font
License 1.1; their licence files are next to them in `src/main/resources/web/fonts/`.
