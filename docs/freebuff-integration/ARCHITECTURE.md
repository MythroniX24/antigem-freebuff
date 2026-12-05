# Architecture

## What the integration is

AntiGem runs **Freebuff's own CLI**, built from its Apache-2.0 source at a pinned
commit with one added headless entry. The CLI does the browser sign-in, the free
session admission, the model catalog and the turn; AntiGem renders the events in
its own chat surface and never handles the session token.

```
AntiGem UI (Compose)
  │  data/agent/freebuff/FreebuffClient.kt        (JSON + SSE, bridge token)
  ▼
Go bridge  /api/freebuff/*                        (agy_ide_bridge/pkg/freebuff)
  │  supervises one host process, authenticates the app
  ▼
Node host  freebuff_host/src/server.mjs           (127.0.0.1, random port + token)
  │  spawns the installed CLI, forwards its NDJSON
  ▼
Freebuff CLI  <linux env>/.antigem_freebuff/cli/headless.js   (Node.js)
  │  official login, session admission, catalog, agent engine
  ▼
freebuff.com  (login page, session API, models, streaming completions)
```

### The CLI package (`freebuff_cli/`)

`freebuff_cli/headless.ts` is the **only file this repo adds** to Freebuff's
source. Built with `bun build --target=node`, it becomes `headless.js` (plus the
tree-sitter tag files Bun emits), zipped into `assets/freebuff_cli.zip`.

Commands, all printing NDJSON on stdout:

| Command | What it does |
| --- | --- |
| `login` | `generateLoginUrl` + poll (Freebuff's own code) → prints the browser URL, then the account; saves credentials through the CLI's own `saveUserCredentials`. |
| `logout` | `logoutUser()` (the CLI's own). |
| `status` | Whether the CLI has a stored account. |
| `models` | The account's catalog via `startFreebuffModelCatalog`. |
| `run` | `callFreebuffSession('POST')` for free-mode admission, then `client.run()` with `handleEvent` streamed as `antigem_event`; run state is written to `--state` so the next turn continues the conversation. |

The headless entry reuses the CLI's internal modules directly
(`utils/auth`, `login/login-flow`, `utils/freebuff-session-api`,
`utils/freebuff-model-catalog`, `utils/codebuff-client`,
`state/freebuff-model-store`, `utils/local-agent-registry`). That is why free
mode works: the session headers, catalog protocol, device-key signing and model
handle selection are the CLI's own, not a reimplementation.

### The runtime host (`freebuff_host/`)

- `src/cli.mjs` — spawns `headless.js`, parses NDJSON, keeps the login process
  alive while the user is in the browser, and maps run events to the app.
- `src/server.mjs` — the HTTP surface:
  - `GET /v1/auth/status`, `POST /v1/auth/login`, `GET /v1/auth/login/status`,
    `POST /v1/auth/logout` — browser sign-in;
  - `POST /v1/models` — the CLI's catalog (no API key needed);
  - `POST /v1/runs` — SSE stream: `run_started`, `agent_event` (each
    PrintModeEvent verbatim), `run_finished`, `run_error`;
  - `POST /v1/runs/:id/cancel`, `POST /v1/approvals/:id`, `GET /v1/sessions`,
    `DELETE /v1/sessions/:id`, `GET /health`.
  - A request **with** an `apiKey` keeps the older key-based SDK path
    (`src/runner.mjs`) for BYOK users.
- `src/sessions.mjs` / `src/workspace.mjs` / `src/approvals.mjs` — conversation
  state, workspace confinement, approval handshake for the key-based path.

### The Go bridge

`agy_ide_bridge/pkg/freebuff` is unchanged by this step: it starts the host with
`--freebuff-host`, `--state-dir $HOME/.antigem_freebuff/sessions` and a random
token, waits for `/health`, and relays `/api/freebuff/*` with SSE flushing. The
host finds the CLI beside its own state (`$HOME/.antigem_freebuff/cli`), which is
where `FreebuffRuntime.cliDir()` unpacks `freebuff_cli.zip`.

### Android

- `FreebuffRuntime` — unpacks `freebuff_host.zip` and `freebuff_cli.zip` into the
  app's files/home with a zip-slip guard, and apt-installs Node.js when missing.
- `FreebuffClient` — bridge HTTP: auth status/login/login-status/logout, catalog,
  run (SSE), cancel, session delete.
- `FreebuffChatBackend` — `AgentChatBackend`: maps PrintModeEvents onto
  `ChatMessage`/`ToolCall`, owns the transcript, the slash commands, the model
  picker and the sign-in state.
- `FreebuffSettingsScreen` — install the runtime, sign in (opens the browser),
  poll the sign-in, choose the model and effort, edit skills/MCP, sign out.

## Why a CLI build rather than the SDK alone

The free tier is enforced by Freebuff's server per account and session, and the
catalog/completions path is signed by the CLI's device key. The published
`@codebuff/sdk` takes an API key, which is the paid developer path, not the free
one. Reusing the real client keeps every server rule intact and keeps the
integration honest (see [AUTH.md](AUTH.md)). The trade-off is that a CLI process
runs per turn and the app depends on the CLI's own event/state formats — both are
visible in the code above.
