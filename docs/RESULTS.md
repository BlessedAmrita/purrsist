# Results

All numbers below come from `purrsist bench` on the build machine (Linux VM, 2 CPUs, Java 21),
run on the final code. Run the same commands on your own machine; the fsync numbers in
particular depend on your disk.

## Crash benchmark: Purrsist (durable resume)

Sweep of 8 training runs (2 fail on purpose), scripted planner, publish needs approval.
Each trial: up to 3 SIGKILLs of the worker and its script at random moments, then run to the end.

| Measure | Value |
|---|---:|
| Trials | 200 |
| Trials that were killed at least once | 192 |
| Total SIGKILLs | 501 |
| Trials completed | 200 |
| Trials that published the report more than once | 0 |
| Duplicate publishes in total | 0 |
| Reports different from the no-crash baseline | 0 |
| Extra script executions caused by crashes | 198 |
| Extra script executions per kill | 0.40 |
| Extra LLM calls caused by crashes | 3 |
| Extra LLM calls per kill | 0.01 |
| Trials with any invariant broken | 0 |

Baseline (no crash): 8 script executions, 4 LLM calls, 2148 ms.
Machine: Linux, Java 21.0.13.1, 2 CPUs.

## Crash benchmark: naive restart (no log)

Sweep of 8 training runs (2 fail on purpose), scripted planner, publish needs approval.
Each trial: up to 3 SIGKILLs of the worker and its script at random moments, then run to the end.

| Measure | Value |
|---|---:|
| Trials | 200 |
| Trials that were killed at least once | 185 |
| Total SIGKILLs | 510 |
| Trials completed | 200 |
| Trials that published the report more than once | 7 |
| Duplicate publishes in total | 7 |
| Reports different from the no-crash baseline | 0 |
| Extra script executions caused by crashes | 2042 |
| Extra script executions per kill | 4.00 |
| Extra LLM calls caused by crashes | 472 |
| Extra LLM calls per kill | 0.93 |
| Trials with any invariant broken | 7 |

Baseline (no crash): 8 script executions, 4 LLM calls, 2217 ms.
Machine: Linux, Java 21.0.13.1, 2 CPUs.

## Crash benchmark: Purrsist (durable resume), targeted crash right after publishing

Sweep of 8 training runs (2 fail on purpose), scripted planner, publish needs approval.
Each trial: the worker dies right after the report is published but before that is logged (TOOL_EXEC:10), then is restarted and run to the end.

| Measure | Value |
|---|---:|
| Trials | 30 |
| Trials that were killed at least once | 30 |
| Total SIGKILLs | 30 |
| Trials completed | 30 |
| Trials that published the report more than once | 0 |
| Duplicate publishes in total | 0 |
| Reports different from the no-crash baseline | 0 |
| Extra script executions caused by crashes | 0 |
| Extra script executions per kill | 0.00 |
| Extra LLM calls caused by crashes | 0 |
| Extra LLM calls per kill | 0.00 |
| Trials with any invariant broken | 0 |

Baseline (no crash): 8 script executions, 4 LLM calls, 2073 ms.
Machine: Linux, Java 21.0.13.1, 2 CPUs.

## Crash benchmark: naive restart (no log), targeted crash right after publishing

Sweep of 8 training runs (2 fail on purpose), scripted planner, publish needs approval.
Each trial: the worker dies right after the report is published but before that is logged (TOOL_EXEC:10), then is restarted and run to the end.

| Measure | Value |
|---|---:|
| Trials | 30 |
| Trials that were killed at least once | 30 |
| Total SIGKILLs | 30 |
| Trials completed | 30 |
| Trials that published the report more than once | 30 |
| Duplicate publishes in total | 30 |
| Reports different from the no-crash baseline | 0 |
| Extra script executions caused by crashes | 240 |
| Extra script executions per kill | 8.00 |
| Extra LLM calls caused by crashes | 90 |
| Extra LLM calls per kill | 3.00 |
| Trials with any invariant broken | 30 |

Baseline (no crash): 8 script executions, 4 LLM calls, 2081 ms.
Machine: Linux, Java 21.0.13.1, 2 CPUs.

## Log append benchmark (2000 records of ~150 bytes)

| Mode | Appends per second | Time per append |
|---|---:|---:|
| fsync after every record (Purrsist) | 4,145 | 0.241 ms |
| no fsync (unsafe) | 136,929 | 0.007 ms |

Durability costs about 33x here. A single agent step (an LLM call or a
training run) takes seconds, so ~0.24 ms per record is not the bottleneck.


---

# MCP benchmarks

Run with `purrsist bench --mcp --trials 100`, `purrsist bench --mcp --naive --trials 50` and `purrsist bench --mcp-keys --trials 50`.

## Crash benchmark: Purrsist (durable resume)

Sweep of 8 training runs (2 fail on purpose), scripted planner, publish needs approval.
Each successful run is logged to an MCP tracker with no idempotency key; when Purrsist asks whether to repeat an interrupted call, the answer is no.
Each trial: up to 3 SIGKILLs of the worker and its script at random moments, then run to the end.

| Measure | Value |
|---|---:|
| Trials | 100 |
| Trials that were killed at least once | 99 |
| Total SIGKILLs | 269 |
| Trials completed | 100 |
| Trials that published the report more than once | 0 |
| Duplicate publishes in total | 0 |
| Reports different from the no-crash baseline | 0 |
| Extra script executions caused by crashes | 90 |
| Extra script executions per kill | 0.33 |
| Extra LLM calls caused by crashes | 1 |
| Extra LLM calls per kill | 0.00 |
| MCP tracker entries expected (6 per trial) | 600 |
| Duplicate tracker entries | 0 |
| Missing tracker entries | 30 |
| Trials with a duplicate tracker entry | 0 |
| Trials with any invariant broken | 0 |

Baseline (no crash): 8 script executions, 5 LLM calls, 2466 ms.
Machine: Linux, Java 21.0.13.1, 2 CPUs.

## Crash benchmark: naive restart (no log)

Sweep of 8 training runs (2 fail on purpose), scripted planner, publish needs approval.
Each successful run is logged to an MCP tracker with no idempotency key; when Purrsist asks whether to repeat an interrupted call, the answer is no.
Each trial: up to 3 SIGKILLs of the worker and its script at random moments, then run to the end.

| Measure | Value |
|---|---:|
| Trials | 50 |
| Trials that were killed at least once | 45 |
| Total SIGKILLs | 119 |
| Trials completed | 50 |
| Trials that published the report more than once | 1 |
| Duplicate publishes in total | 1 |
| Reports different from the no-crash baseline | 0 |
| Extra script executions caused by crashes | 567 |
| Extra script executions per kill | 4.76 |
| Extra LLM calls caused by crashes | 137 |
| Extra LLM calls per kill | 1.15 |
| MCP tracker entries expected (6 per trial) | 300 |
| Duplicate tracker entries | 85 |
| Missing tracker entries | 0 |
| Trials with a duplicate tracker entry | 21 |
| Trials with any invariant broken | 1 |

Baseline (no crash): 8 script executions, 5 LLM calls, 2805 ms.
Machine: Linux, Java 21.0.13.1, 2 CPUs.

## Crash benchmark: Purrsist (durable resume)

Sweep of 8 training runs (2 fail on purpose), scripted planner, publish needs approval.
Each successful run is logged to an MCP tracker that de-duplicates on Purrsist's key.
Each trial: up to 3 SIGKILLs of the worker and its script at random moments, then run to the end.

| Measure | Value |
|---|---:|
| Trials | 50 |
| Trials that were killed at least once | 48 |
| Total SIGKILLs | 121 |
| Trials completed | 50 |
| Trials that published the report more than once | 0 |
| Duplicate publishes in total | 0 |
| Reports different from the no-crash baseline | 0 |
| Extra script executions caused by crashes | 35 |
| Extra script executions per kill | 0.29 |
| Extra LLM calls caused by crashes | 0 |
| Extra LLM calls per kill | 0.00 |
| MCP tracker entries expected (6 per trial) | 300 |
| Duplicate tracker entries | 0 |
| Missing tracker entries | 0 |
| Trials with a duplicate tracker entry | 0 |
| Trials with any invariant broken | 0 |

Baseline (no crash): 8 script executions, 5 LLM calls, 2545 ms.
Machine: Linux, Java 21.0.13.1, 2 CPUs.

## Python SDK crash benchmark

`python sdk/python/bench/crash_bench.py --trials 100 --seed 1`. This one ran on a different
machine from the Java numbers above; it is named under the table.

100 trials per loop, seed 1: one SIGKILL at a random moment within a normal run, then the same command again until it finishes.

| | With Purrsist | Without Purrsist |
|---|---|---|
| Runs killed (the rest finished before the kill) | 100 | 100 |
| Every side effect exactly once | 100 of 100 | 26 of 100 |
| Duplicate tracker rows | 0 | 195 |
| Duplicate publishes | 0 | 4 |
| Missing side effects | 0 | 0 |
| Extra model calls (per kill) | 43 (0.43) | 509 (5.09) |
| Extra training runs (per kill) | 34 (0.34) | 259 (2.59) |
| "Run it again?" questions (answered no) | 0 | 0 |
| Clean run time (median of 3) | 1.45 s | 1.30 s |

Machine: Linux 6.18.33.2-microsoft-standard-WSL2, Python 3.10.12, 6 CPUs.

The loop (`sdk/python/bench/agent_app.py`): 12 model calls (a fixed plan with a delay, so
every trial costs nothing and does the same work), 5 trainings, 5 tracker rows through a
step that passes `step_key()` to a tracker that ignores repeated keys, and one publish
(not safe to repeat). Without Purrsist, the same loop with the decorators removed; its
tracker key is new on every call, as in a loop without durable step identity. Side
effects are counted in files outside the run folder.

- Purrsist's extra model calls and trainings are calls that were running when killed:
  their result was never saved, so they run again. A finished one never does.
- No kill landed in the few milliseconds between "publish started" and "publish
  finished", so the "run it again?" question never came up here. That window is tested
  deterministically by `test_crash.py` (`TOOL_STARTED` points).
