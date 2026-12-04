# antigem-freebuff-host

The Freebuff runtime as AntiGem's bridge starts it: the official `@codebuff/sdk`
(Apache-2.0) behind a small JSON + Server-Sent-Events API on loopback.

```
node src/index.mjs --port 0 --token <secret> --workspace <project root>...
```

| Flag | Meaning |
| --- | --- |
| `--port` | Loopback port (0 = any free one; the ready line prints the real one) |
| `--token` | Required `x-antigem-token` on every route except `/health` |
| `--workspace` | A project root the agent may work in; repeatable, first one is the default `cwd` |
| `--state-dir` | Where per-conversation `RunState` JSON lives (mode 0600) |
| `--api-base` | Freebuff base URL (default `https://freebuff.com`) |
| `--agent` | Freebuff agent id used when the request names no model |

## Routes

| Route | Body | Answer |
| --- | --- | --- |
| `GET /health` | — | `{ok, version, runs}` |
| `POST /v1/account/verify` | `{apiKey}` | `{email, id}` or 401 `auth_failed` |
| `POST /v1/models` | `{apiKey}` | `{source, models[], supportsModelSelection}` |
| `POST /v1/runs` | `{sessionId, prompt, apiKey, cwd?, model?}` | SSE stream |
| `POST /v1/runs/:id/cancel` | — | `{cancelled:true}` |
| `POST /v1/approvals/:id` | `{decision:"allow"\|"deny"}` | `{decision}` |
| `GET /v1/sessions` | — | `{sessions:[id]}` |
| `DELETE /v1/sessions/:id` | — | `{deleted:true}` |

SSE events: `run_started`, `agent_event` (a `PrintModeEvent` from the engine, verbatim),
`approval_request`, `approval_result`, `run_state`, `run_finished`, `run_error`.

## Notes

- The API key travels in the request body and is never written to disk or logged.
- A terminal command is denied unless the app approves it; approvals expire after five minutes.
- A cancelled turn keeps the conversation's previous `RunState`.
- `cwd` must resolve inside one of the `--workspace` roots.
- `npm ci` installs the SDK; `node --test test/server.test.mjs` runs the protocol tests.

Licensed GPL-3.0-or-later as part of AntiGem. Uses `@codebuff/sdk` under Apache-2.0; see
`NOTICE`.
