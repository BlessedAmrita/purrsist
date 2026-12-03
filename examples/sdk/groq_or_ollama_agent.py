# SPDX-License-Identifier: Apache-2.0
"""The same agent loop with the openai package, against any OpenAI-compatible server.

    pip install -r requirements-openai.txt
    export GROQ_API_KEY=...;  python groq_or_ollama_agent.py groq
    ollama pull lfm3:1.7b;    python groq_or_ollama_agent.py ollama     (local, free, no key)

Kill it any time, then run the same command again.
"""

from __future__ import annotations

import json
import os
import sys

from openai import OpenAI

import lab_tools
import purrsist

PROVIDERS = {
    # name: (base URL, environment variable with the key or None, default model with tool use)
    "groq": ("https://api.groq.com/openai/v1", "GROQ_API_KEY", "openai/gpt-oss-20b"),
    "ollama": ("http://localhost:11434/v1", None, "lfm3:1.7b"),
}

TOOLS = [{"type": "function", "function": t} for t in lab_tools.TOOLS]


@purrsist.step(retries=3)
def ask_model(provider: str, model: str, messages: list[dict]) -> dict:
    base_url, key_env, _ = PROVIDERS[provider]
    # The key is read inside the step, never passed as an argument: arguments are logged.
    client = OpenAI(base_url=base_url, api_key=os.environ[key_env] if key_env else "ollama")
    message = client.chat.completions.create(model=model, messages=messages, tools=TOOLS).choices[0].message
    # Only the standard fields: providers add their own (Groq: "reasoning") that others refuse.
    answer: dict = {"role": "assistant", "content": message.content}
    if message.tool_calls:
        answer["tool_calls"] = [{"id": c.id, "type": "function",
                                 "function": {"name": c.function.name, "arguments": c.function.arguments}}
                                for c in message.tool_calls]
    return answer


def run_tool(call: dict) -> dict:
    try:
        args = json.loads(call["function"]["arguments"] or "{}")
    except json.JSONDecodeError:
        return {"error": "arguments were not valid JSON"}
    return lab_tools.call(call["function"]["name"], args if isinstance(args, dict) else {})


@purrsist.workflow("openai-compatible-lab", max_steps=80)
def main(goal: str, provider: str, model: str) -> str:
    messages: list[dict] = [{"role": "system", "content": lab_tools.SYSTEM}, {"role": "user", "content": goal}]
    for _ in range(25):
        answer = ask_model(provider, model, messages)
        messages.append(answer)
        if not answer.get("tool_calls"):
            return answer.get("content") or ""
        for call in answer["tool_calls"]:
            messages.append({"role": "tool", "tool_call_id": call["id"], "content": json.dumps(run_tool(call))})
    return "Stopped after 25 rounds without a final answer."


if __name__ == "__main__":
    provider = sys.argv[1] if len(sys.argv) > 1 else "groq"
    if provider not in PROVIDERS:
        sys.exit(f"Usage: python groq_or_ollama_agent.py [{'|'.join(PROVIDERS)}]")
    key_env = PROVIDERS[provider][1]
    if key_env and not os.environ.get(key_env):
        sys.exit(f"Set {key_env} first.")
    print(main(lab_tools.GOAL, provider, os.environ.get("MODEL", PROVIDERS[provider][2])))
