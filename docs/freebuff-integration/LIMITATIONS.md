# Limitations and remaining work

Everything below is a real gap, not a TODO dressed up as done.

## Not implemented

1. **Agent registration in the app.** `pending/FreebuffChatBackend.kt` implements
   `AgentChatBackend`, but it is not registered. Doing so needs an `AgentKind.FREEBUFF` value and
   a branch in every exhaustive `when` over agents — 59 `AgentKind.DSH ->` sites in this tree —
   and this environment (4 GB) cannot compile AntiGem to verify the sweep: the Kotlin daemon is
   OOM-killed at 1.7 GB, 2.3 GB and 2.8 GB heaps. The file is parked so the tree is not left in a
   state that probably fails to compile.
2. **Settings UI.** No `FreebuffSettingsScreen` was written. The account flows it needs exist in
   `FreebuffPreferences` / `FreebuffChatBackend` (connect with verification, status, disconnect,
   refresh models, choose workspace).
3. **Model picker.** The catalog and selection plumbing exist; the picker row was not added to
   `ui/models` or `ui/agents`, for the same compile reason.
4. **Approval UI.** The runtime raises approvals and the client can answer them; no card was
   added to the chat. Until then the runtime denies every terminal command after five minutes,
   which is the safe default.

## Upstream gaps that no client can fix

1. **Free-tier models are not available to third-party clients.** The catalog and completions
   path is bound to per-install Ed25519 device keys minted by Freebuff's own CLI/Desktop
   (`/api/v1/freebuff/device-keys`). This integration therefore uses an API key from the user's
   Freebuff account; whether that key may call a given model is the server's decision and is
   surfaced as an auth error, never worked around.
2. **Published SDK vs. repository SDK.** npm `@codebuff/sdk@0.10.7` (what the host installs) does
   not expose `terminalCommandBroker`, `byok` or `requestHeaders`, though the repository's
   `sdk/src` does. Consequences:
   - terminal approval is implemented with `overrideTools.run_terminal_command` and the host's own
     `bash` invocation, not the SDK's broker;
   - file tools (`write_file`, `str_replace`, `apply_patch`, `read_files`) are confined only by the
     run's working directory, which is validated against the allowed project roots. Absolute-path
     escapes by a tool are not intercepted. This is weaker than AntiGem's other agents, whose
     bridge enforces per-tool policy.
   - BYOK (the user's own OpenRouter key) is not usable until the SDK is built from source.
3. **Model→agent mapping.** A run is identified by a Freebuff agent id; when a catalog handle is
   chosen the host sends an inline agent definition carrying that handle. That keeps the engine
   and its tools, but the server-registry agent the Freebuff CLI would pick (its own orchestration
   prompt) is not reproduced. It is unverified against a live account because no credentials were
   available here.
4. **No usage/quota display.** `/api/v1/usage` exists for the CLI, but no endpoint is confirmed for
   an API key, so no numbers are shown rather than guessed.

## Environment limitations of this work

- **No APK was built and no device was used.** The sandbox has no Android device and 4 GB of RAM;
  Kotlin compilation was attempted four times and failed on memory, not on a code error.
- **No live-account test.** No Freebuff credentials exist here. Catalog/verify/run were exercised
  against a local fake backend built from the documented response shapes, and the real backend
  answered 404 to the unauthenticated probes recorded in [ARCHITECTURE.md](ARCHITECTURE.md).
- **Android compatibility of Node 22 + the SDK is untested.** Node 22 and Bun are installable in
  Termux, and the host uses only `node:http`, `node:crypto`, `node:child_process` and
  `@codebuff/sdk`. `@codebuff/sdk` pulls `web-tree-sitter`, `undici` and a ripgrep binary; whether
  all of them run under Termux on arm64 must be tested on the device. If Node is unusable, the
  same host runs under Bun (`--freebuff-node bun`), which is what Freebuff's CLI targets.
- **Bun was not tested here** (not installed in the sandbox); Node 24 ran the host.

## What the app wiring does and does not cover

Done in the app (compiled by CI, see the `Build APK` workflow):

- `AgentKind.FREEBUFF` exists, so the agent appears in the first-launch picker, the new-chat agent
  picker, the chat history drawer's agent filter and the settings agent list.
- Its chats open on the normal chat surface, with their own message, model and streaming state
  (`ChatViewModel.byAgent` is seven-way now), so typing, Stop, rename, delete, archive, fork and
  export go to the Freebuff backend instead of Antigravity's.
- Settings → Freebuff connects a key (verified with Freebuff before it is sealed in the Android
  Keystore), shows the runtime's state, reloads the model catalog, lists the models and signs out.
- A pending tool approval shows as an Allow/Deny dialog in the chat; the turn is cancelled by Stop.
- The bridge is started with `--no-freebuff` while the agent is off.

Still missing, and honest about it:

- **No device run.** Nothing here has been executed on a phone: the Kotlin compiles, and only the
  Node host and the Go supervisor have tests. The account, catalog and run paths are unproven
  against the real service (the unauthenticated probes answered 404).
- **The Node runtime is not bundled.** `freebuff_host` is in the repo but is not extracted into the
  app's files directory / installed with Node on the device yet, so on a phone the runtime reports
  "not installed" until that packaging step exists. The `--freebuff-host` flag is wired, the
  bundle is not.
- **No slash commands, skills, MCP or reasoning-effort controls** for this agent: `/` commands are
  empty for Freebuff chats, `AgentSkillsClient` maps it to a route the host does not serve, and
  Jarvis refuses to drive it ("Jarvis can't run tasks in a Freebuff chat yet").
- **No dedicated chat UI**: it borrows the generic surface, so there is no Freebuff-specific status
  card, usage meter, subagent tree or tool-approval list beyond the dialog above.
- **New strings are English only** (the Freebuff settings page, agent labels); the app's other
  languages fall back to them.
- Approvals are answered one at a time, first-in-first-out; the host still denies unanswered
  approvals after five minutes.
