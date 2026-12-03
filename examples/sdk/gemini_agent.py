# SPDX-License-Identifier: Apache-2.0
"""A Gemini agent loop (Google's google-genai package, function calling) made crash-safe.

    pip install -r requirements-gemini.txt
    export GEMINI_API_KEY=...
    python gemini_agent.py            # kill it any time, then run the same command again

publish_report waits for approval: python -m purrsist approve <run-id>, or the dashboard.
"""

from __future__ import annotations

import os
import sys

from google import genai
from google.genai import types

import lab_tools
import purrsist

MODEL = os.environ.get("GEMINI_MODEL", "gemini-3.5-flash-lite")


@purrsist.step(retries=3)
def ask_gemini(model: str, history: list[dict]) -> dict:
    # Steps take and return plain JSON, so the SDK's objects are converted at the edges.
    # The key is read here, inside the step, and never passed as an argument: arguments
    # are stored in the run's log.
    client = genai.Client(api_key=os.environ["GEMINI_API_KEY"])
    response = client.models.generate_content(
        model=model,
        contents=[types.Content.model_validate(c) for c in history],
        config=types.GenerateContentConfig(
            system_instruction=lab_tools.SYSTEM,
            tools=[types.Tool(function_declarations=[
                types.FunctionDeclaration(name=t["name"], description=t["description"],
                                          parameters_json_schema=t["parameters"]) for t in lab_tools.TOOLS])],
            automatic_function_calling=types.AutomaticFunctionCallingConfig(disable=True),
        ),
    )
    if not response.candidates or response.candidates[0].content is None:
        raise RuntimeError(f"Gemini returned no answer: {response.prompt_feedback}")
    # mode="json" keeps Gemini's thought signatures (bytes) as text; it must get them back unchanged.
    return response.candidates[0].content.model_dump(mode="json", exclude_none=True)


@purrsist.workflow("gemini-lab", max_steps=80)
def main(goal: str, model: str) -> str:
    history: list[dict] = [{"role": "user", "parts": [{"text": goal}]}]
    for _ in range(25):
        content = ask_gemini(model, history)
        history.append(content)
        parts = content.get("parts", [])
        calls = [p["function_call"] for p in parts if "function_call" in p]
        if not calls:
            return "".join(p.get("text", "") for p in parts if not p.get("thought"))
        history.append({"role": "user", "parts": [
            {"function_response": {"name": c["name"], "response": lab_tools.call(c["name"], c.get("args", {}))}}
            for c in calls]})
    return "Stopped after 25 rounds without a final answer."


if __name__ == "__main__":
    if not os.environ.get("GEMINI_API_KEY"):
        sys.exit("Set GEMINI_API_KEY first (https://aistudio.google.com/apikey).")
    print(main(lab_tools.GOAL, MODEL))
