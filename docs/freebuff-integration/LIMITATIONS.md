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

## Suggested next steps, in order

1. On a machine with ≥8 GB free, apply the pending backend + `AgentKind.FREEBUFF` sweep and
   compile `:app:compileDebugKotlin`; fix the exhaustive `when` sites the compiler reports.
2. Add the settings screen and the model picker row; wire the approval card to
   `pendingApprovals` / `answerApproval`.
3. Build the Termux bundle: install Node 22 in the environment, `npm ci` inside `freebuff_host`,
   and extract it into the app's files directory; pass `--freebuff-host` from
   `LocalServerManager`.
4. Test on a device with a real Freebuff key: connect, catalog, one multi-agent task, approval,
   cancel, restart-restore.
