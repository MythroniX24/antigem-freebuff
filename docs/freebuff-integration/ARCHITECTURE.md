# Architecture

## Source analysis (what the code actually does)

### Freebuff / Codebuff (`CodebuffAI/freebuff`, Apache-2.0)

| Concern | Where | Finding |
| --- | --- | --- |
| Sign-in | `cli/src/login/login-flow.ts`, `cli/src/utils/codebuff-api.ts` | `POST /api/auth/cli/code` returns a browser `loginUrl` + `fingerprintHash`; the CLI polls `POST /api/auth/cli/status` until the browser approves, then saves `{id,email,name,authToken,fingerprintId,fingerprintHash}` to `~/.config/manicode/credentials.json` (`sdk/src/credentials.ts`). `POST /api/auth/cli/logout` ends it. It is a first-party CLI flow, not a documented third-party OAuth/device-code grant. |
| Model access | `sdk/src/impl/model-provider.ts` | Completions go to the Codebuff/Freebuff backend with the account token as a bearer credential; a BYOK path exists for the user's own provider key. |
| Model catalog | `common/src/types/freebuff-model-catalog.ts`, `cli/src/utils/freebuff-model-catalog.ts` | `GET /api/v1/freebuff/models` returns per-account rows: `key` (persist), `handle` (send on the wire, rotates), badges, multimodal/premium flags, `refreshAt`. **Catalog and completions requests are signed with an Ed25519 device key** (`/api/v1/freebuff/device-keys`, `x-freebuff-device-key/-ts/-sig`). |
| Agent engine | `packages/agent-runtime/`, `sdk/src/run.ts`, `agents/` | Multi-agent orchestration (`spawn_agents`), file tools, terminal, code search, compaction, project understanding. The public `@codebuff/sdk` (npm, 0.10.7) exposes `CodebuffClient.run()` with `handleEvent` (PrintModeEvents), `previousRun` continuation, `agentDefinitions`, `customToolDefinitions`, `overrideTools`, `signal`. |
| Licensing | `LICENSE`, `NOTICE`, `sdk/package.json` | Apache-2.0; SDK published to npm; redistribution permitted with notices. |

Two consequences shape the integration:

1. **There is no public third-party sign-in.** The CLI endpoints exist, but nothing documents them
   as an API for other apps, and the catalog/completions path is additionally gated by per-install
   device signing. A third-party app that reused that path would be impersonating a first-party
   client. This integration therefore does not do it (see [AUTH.md](AUTH.md)).
2. **The agent engine itself *is* embeddable.** `@codebuff/sdk` is a published Apache-2.0 package
   whose documented embedding path is the SDK, not the CLI. That is what `freebuff_host/` runs.

Probe recorded from this environment (no credentials): `GET https://freebuff.com/api/v1/freebuff/models`
answers **404** unauthenticated, and `GET /v1/models` on the documented developer base
(`https://freebuff.com/api/v1/paid`) also answers 404 without a key. The host reports that as
`catalog_unavailable` instead of inventing a list.

### AntiGem (`Santoshkurmi/antigem`, GPL-3.0)

| Concern | Where | Finding |
| --- | --- | --- |
| UI | `app/src/main/java/ai/antigem/ui/` | Jetpack Compose screens: chat, IDE, browser, settings, model picker. |
| Agent abstraction | `data/agent/AgentChatBackend.kt` | One interface per agent: conversations, messages, streaming flag, send/stop/select/delete/fork, `retryConnections`, `onAppForegrounded`. |
| Agent routing | `ui/chat/ChatViewModel.kt` | `byAgent(...)` combines every backend's `StateFlow` and picks by `Conversation.agent`; `dispatch`, `stopStreaming`, `startNewChat`, `selectConversation` switch on `AgentKind` (AGY, CLAUDE, OPENCODE, CODEX, DSH, LOCAL). |
| Backends | `data/agent/{agy,claude,codex,opencode,dsh,local}` | All remote ones talk to the Go bridge over loopback HTTP/WebSocket with a framed security-token header; they stream structured events, never terminal text. |
| Bridge | `agy_ide_bridge/` (Go) | Supervises per-agent processes, exposes `/api/<agent>/*`, relays WebSockets, owns terminals/git/MCP/plugins. `main.go` mounts each manager on a path (e.g. `/api/codex/`), with a `--no-<agent>` switch. |
| Bridge flags from the app | `data/agent/AgentPreferences.kt` | `bridgeFlags()` passes `--no-claude`, `--no-dsh`, … for disabled agents. |
| Secure storage | `data/miniapps/MiniAppSigning.kt`, `data/netcap/NetcapCert.kt` | Android Keystore AES keys are the established pattern for app-held secrets. |
| Linux environment | Termux packages + `LocalServerManager` | Node 22/Bun are installable there; this is where the Freebuff runtime runs. |

## The integration

```
AntiGem UI (Compose)
  │  data/agent/freebuff/FreebuffClient.kt   (JSON + SSE, token header)
  ▼
Go bridge  /api/freebuff/*                  (agy_ide_bridge/pkg/freebuff)
  │  supervises one process, forwards the request with its own secret
  ▼
Node host  freebuff_host/src/server.mjs     (127.0.0.1, random port + token)
  │  official @codebuff/sdk
  ▼
Freebuff engine: agents, subagents, file tools, terminal, code search
  │
  ▼
Freebuff backend (models, streaming, tool decisions)
```

### Runtime host (`freebuff_host/`)

- `src/server.mjs` — the HTTP surface. `POST /v1/runs` answers with Server-Sent Events:
  `run_started`, `agent_event` (each SDK `PrintModeEvent` verbatim), `approval_request`,
  `approval_result`, `run_state`, `run_finished`, `run_error`.
- `src/runner.mjs` — builds the `CodebuffClient` per call with the key from the request body,
  forwards events, maps a chosen catalog handle onto an inline agent definition, and gates
  `run_terminal_command` behind the approval handshake.
- `src/catalog.mjs` — the only place a model list comes from: the backend. Two official
  endpoints are tried (`/api/v1/freebuff/models`, then the OpenAI-compatible `/v1/models`);
  the answer records its `source`, and `supportsModelSelection` is true only when the backend
  speaks the handle protocol.
- `src/sessions.mjs` — opaque `RunState` per conversation, written `0600` beside the runtime's
  state; the API key is never part of it.
- `src/approvals.mjs` — pending approvals deny themselves after five minutes and on cancellation.
- `src/workspace.mjs` — every `cwd` is resolved (symlinks included) and must be inside the
  bridge-provided project roots.

### Go bridge (`agy_ide_bridge/pkg/freebuff`)

`Manager` owns one host process: it finds Node (`node`, then `bun`), binds a free loopback port,
passes the workspace roots and a random token, waits for `/health` (never a fixed sleep), relays
`/api/freebuff/*` with `FlushInterval: -1` so SSE streams, restarts after a crash on the next
request, and stops the child on shutdown. `--no-freebuff` disables it; `--freebuff-host` and
`--freebuff-node` point it at the extracted host and a specific runtime.

### Android provider

- `FreebuffPreferences` — the account: the API key is sealed with AES-256-GCM under an Android
  Keystore key and only the sealed blob is stored; email, chosen model and workspace are plain.
- `FreebuffClient` — status/start, account verification, catalog, run (SSE parser), cancel,
  approval answer, session delete. All calls go through the bridge's authenticated client.
- `FreebuffChatStore` — AntiGem-owned transcript per conversation (the runtime keeps the
  model-facing state, the app keeps what the user sees).
- `docs/freebuff-integration/pending/FreebuffChatBackend.kt` — the `AgentChatBackend`
  implementation, written but **not merged**: registering it requires a new `AgentKind` value and
  a branch in every exhaustive `when` over agents (59 sites in this tree), and this environment
  cannot compile the app to verify that sweep. See [LIMITATIONS.md](LIMITATIONS.md).
