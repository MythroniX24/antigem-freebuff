# Limitations and remaining work

Everything below is a real gap, not a TODO dressed up as done.

## What is in the app now

- `AgentKind.FREEBUFF` is registered, so the agent appears in the first-launch picker, the
  new-chat agent picker, the history drawer's filter and Settings → Agents.
- Its chats use the normal chat surface; typing, Stop, rename, delete, archive, fork, export and
  message history all go to the Freebuff backend.
- **The runtime ships inside the APK.** `freebuff_host/` (its `src/` and the `@codebuff/sdk`
  `node_modules/`) is packed by the `bundleFreebuffRuntime` Gradle task into
  `assets/freebuff_host.zip`; `FreebuffRuntime.kt` unpacks it into the app's files on first use and
  re-unpacks after an app update. The bridge is started with `--freebuff-host` (and
  `--freebuff-node` when Node is present) by `LocalServerManager.resolveServerCommand`.
- **Node.js is installed on demand**: when the runtime is missing Node, the app runs
  `apt-get install nodejs` in its own Linux environment (`FreebuffRuntime.ensureNode`), once. The
  settings page shows the state and a button to reinstall.
- **Chat commands** the app answers itself: `/help`, `/new`, `/stop`, `/models`, `/model <name>`,
  `/effort lite|normal|max`, `/workspace [path]`, `/status`, `/skills`, `/connect`. They appear in
  the chat's "/" menu; anything else starting with "/" goes to the agent unchanged.
- **Reasoning effort**: Settings → Freebuff and `/effort` choose `lite` / `normal` / `max`, sent
  with each turn as the SDK's `costMode` ("Default" leaves it to the engine).
- **Skills**: `~/.antigem_freebuff/skills/<name>/SKILL.md` is the host's `--skills-dir`, the SDK's
  own skills directory; the agent lists and loads them by name. Settings shows the folder and a
  reload button, `/skills` lists them.
- **MCP servers**: `~/.antigem_freebuff/mcp.json` (Claude Code's `{"mcpServers": {…}}` format) is
  read by the host before each turn and attached to the run's agent definition. The settings page
  edits and saves it.
- Tool approvals are Allow/Deny dialogs in the chat; unanswered ones are denied after five minutes.

## Remaining gaps in the app

1. **No device run.** Nothing here has been executed on a phone. CI compiles the Kotlin and builds
   the APK; the runtime, Node install, commands, skills, MCP and effort paths are unproven on
   hardware.
2. **Ubuntu chroot mode does not get the runtime.** `resolveServerCommand` passes
   `--freebuff-host` only outside the chroot (the app's files folder is not the chroot's), so in
   chroot mode Freebuff reports "not installed" rather than failing obscurely.
3. **APK size.** Bundling the runtime adds ~26 MB compressed.
4. **No dedicated Freebuff chat UI.** It borrows the generic surface: no Freebuff-specific status
   card, usage meter or subagent tree (subagents still show as tool rows).
5. **Approvals are answered one at a time**, first-in-first-out.
6. **New strings are English only** (settings page, agent labels, command answers); other
   languages fall back to English.
7. **Jarvis refuses to drive Freebuff** ("Jarvis can't run tasks in a Freebuff chat yet") instead
   of silently falling back to another agent.

## Upstream gaps that no client can fix

1. **Free-tier models are not available to third-party clients.** The catalog and completions
   path is bound to per-install Ed25519 device keys minted by Freebuff's own CLI/Desktop
   (`/api/v1/freebuff/device-keys`). This integration uses an API key from the user's Freebuff
   account; whether that key may call a given model is the server's decision and is surfaced as an
   auth error, never worked around.
2. **Published SDK vs. repository SDK.** npm `@codebuff/sdk@0.10.7` (what the host installs) does
   not expose `terminalCommandBroker`, `byok` or `requestHeaders`, though the repository's
   `sdk/src` does. Consequences:
   - terminal approval is implemented with `overrideTools.run_terminal_command` and the host's own
     `bash` invocation, not the SDK's broker;
   - file tools (`write_file`, `str_replace`, `apply_patch`, `read_files`) are confined only by the
     run's working directory, which is validated against the allowed project roots. Absolute-path
     escapes by a tool are not intercepted. This is weaker than AntiGem's other agents, whose
     bridge enforces per-tool policy;
   - BYOK (the user's own OpenRouter key) is not usable until the SDK is built from source.
3. **Model→agent mapping.** A run is identified by a Freebuff agent id; when a catalog handle or an
   MCP server is chosen the host sends an inline agent definition. That keeps the engine and its
   tools, but the server-registry agent the Freebuff CLI would pick (its own orchestration prompt)
   is not reproduced.
4. **No usage/quota display.** `/api/v1/usage` exists for the CLI, but no endpoint is confirmed for
   an API key, so no numbers are shown rather than guessed.

## What has and has not been verified

- **Verified here:** the runtime host's protocol (14 Node tests), the Go supervisor (5 Go tests,
  `go vet` clean), the bridge end to end against the real host process, and — in CI — the Kotlin
  compile and the APK build.
- **Not verified:** anything on a phone, a live Freebuff account (no credentials exist here; the
  unauthenticated probes answered 404), and the real SDK runner (`src/runner.mjs`), which needs a
  key. Android compatibility of Node 22 + `@codebuff/sdk` on arm64 is untested; the SDK ships only
  JavaScript and WebAssembly (no `.node` binaries), which is why it is expected to work, and Bun is
  the documented fallback (`--freebuff-node bun`).
