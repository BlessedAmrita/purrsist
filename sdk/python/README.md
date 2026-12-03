# Purrsist Python SDK

Crash-safe steps for your own agent loop: kill it at any moment, run the same command
again, and it carries on without redoing finished steps or repeating side effects.
A library, not a server; standard library only; Python 3.10+; sync and `async`.

It writes the same run folder as the Java runtime ([docs/LOG_FORMAT.md](../../docs/LOG_FORMAT.md)),
so `purrsist serve` (the dashboard) and `purrsist status` show SDK runs too.

## Install

From GitHub. The `purrsist` name on PyPI belongs to an unrelated package: do not
`pip install purrsist`.

```
pip install "git+https://github.com/BlessedAmrita/purrsist#subdirectory=sdk/python"
```

## Use

```python
import purrsist

@purrsist.step(retries=3)
def ask_model(messages: list[dict]) -> dict:
    message = client.chat.completions.create(model=MODEL, messages=messages).choices[0].message
    return {"role": "assistant", "content": message.content}   # a plain dict, not the SDK's object

@purrsist.step()
def train(lr: float) -> dict: ...                          # safe to repeat: just costs time

@purrsist.step(safe_to_repeat=False, honors_key=True)
def record(row: dict) -> None:
    tracker.log(row, idempotency_key=purrsist.step_key())  # the service ignores repeats

@purrsist.step(safe_to_repeat=False, needs_approval=True)
def publish(report: str) -> str: ...                       # waits for a person's yes

@purrsist.workflow("lr-agent")
def main(goal: str) -> str:
    ...                                                    # your loop, calling the steps

print(main("find the best learning rate"))
```

Working agents: [examples/sdk](../../examples/sdk) (Gemini, Groq, Ollama, and a crash
demo that needs no key).

## Rules

| | |
|---|---|
| **Steps take and return JSON** | dicts, lists, strings, numbers, booleans, `None`. Return plain dicts from model calls, not the provider's objects. No pickle: the log stays readable and safe to load. |
| **Code between steps is deterministic** | Anything random, time-based or I/O goes inside a step. On resume the steps must come in the same order with the same arguments, or you get `WorkflowChanged`. |
| **Keys are not arguments** | Read API keys from the environment *inside* the step. Arguments and results are stored in the run folder in plain text. |
| **Errors** | A step that fails all attempts raises `purrsist.StepFailed` in the workflow (the original type and message are on it). Raise `purrsist.Permanent` to say "retrying cannot help". A denied approval raises `purrsist.Denied`. |

## Which run a call continues

A workflow is identified by its name and its inputs, like a DBOS workflow ID:

| The newest run of this workflow is... | Calling it again |
|---|---|
| unfinished, same inputs | continues it |
| unfinished, other inputs | raises `InputsChanged` (finish or cancel it, or `PURRSIST_FRESH=1`) |
| completed, same inputs | returns the recorded result and runs nothing ("already completed at ...") |
| anything else | starts a new run |

`PURRSIST_FRESH=1` always starts a new run. `PURRSIST_RUNS_DIR` picks the runs folder
(default `./runs`).

## Steps that are not safe to repeat

`safe_to_repeat=False` logs that the step *started* before running it. If a crash leaves
it started but unfinished, nobody knows whether it happened:

- `honors_key=True`: it runs again with the same `purrsist.step_key()`, and the service
  ignores the repeat.
- otherwise a person is asked: "may already have run before a crash; run it again?"

## See, approve, cancel

```
python -m purrsist list
python -m purrsist status <run-id>
python -m purrsist approve <run-id>        # or deny
python -m purrsist cancel <run-id>
```

The Java `purrsist` command and the dashboard do the same.

## Limits

- One step at a time per workflow (no parallel steps). Steps called from other threads
  are refused.
- One machine: the run folder is shared through POSIX file locks.
- Step arguments and results are stored in plain text.
- Arguments over 64 KB are stored as a hash and a preview; results are always stored whole.
