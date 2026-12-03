# Security

## Reporting

Please report security problems privately, through GitHub's "Report a vulnerability"
(Security tab), not in a public issue. You should get a reply within a week.

## What Purrsist protects, and how

| Risk | Protection |
|---|---|
| Someone else using your dashboard | Listens on 127.0.0.1 by default. Every API call needs a random 128-bit token, compared in constant time |
| A web page you visit attacking the dashboard | The token is sent in a header, not a cookie, so other sites cannot use it. The page cannot be framed (`frame-ancestors 'none'`, `X-Frame-Options: DENY`) |
| The token leaking | `Referrer-Policy: no-referrer`; API responses are `no-store` |
| An LLM writing something harmful into the page | Strict Content Security Policy (no inline code); run data only inserted as text |
| The agent running arbitrary commands | Only scripts and MCP tools listed in the job file, only declared parameters with checked types; text values may not start with `-` |
| Your API key leaking | Read from an environment variable only; never written to the job file or log; removed from the environment of scripts and MCP servers (`GEMINI_API_KEY`, or the variable named in `apiKeyEnv`) |
| An API key sent in clear text | The OpenAI-compatible client sends a key only over HTTPS, or plain HTTP to this machine (Ollama) |
| A run folder that runs code when read | Logs are JSON only, never pickle; the Python SDK refuses values that are not JSON |
| Unsafe YAML | Job files are parsed with SnakeYAML's `SafeConstructor` |
| Repeating a dangerous action after a crash | Idempotency keys; if an MCP call may have run, a person decides |

## Known limits

- Started with `--host 0.0.0.0` (or inside WSL by default), anyone on your network who has
  the link can approve steps. Keep the link private and prefer a trusted network.
- The dashboard has no HTTPS. Do not expose it to the internet; to reach it from elsewhere,
  use an SSH tunnel or a private network (for example Tailscale).
- Scripts and MCP servers you list run with your user's permissions. Only list ones you trust.
- Python SDK: step arguments and results are stored in plain text in the run folder.
  Read API keys from the environment inside a step; never pass them as arguments.
  Anyone who can write the run folder can approve steps, as with the Java runtime.
