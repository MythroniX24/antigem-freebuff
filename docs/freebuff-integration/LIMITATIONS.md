# Limitations and remaining work

Everything below is a real gap, not a TODO dressed up as done.

## What works in the code

- **Sign in with Freebuff in the browser.** Settings → Freebuff asks the installed
  CLI for a login URL, opens it, and polls until the account approves it. No API
  key is typed. The session lives in the CLI's own store
  (`$HOME/.config/manicode`), so a terminal `freebuff login` and AntiGem share it.
- **The Freebuff CLI ships in the APK.** `freebuff_cli/build.sh` builds it from
  upstream's Apache-2.0 source at a pinned commit; `FreebuffRuntime` unpacks
  `assets/freebuff_cli.zip` and the host runs it on the environment's Node.js.
- **Chat turns** stream the CLI's own events (text, tool calls/results, subagents,
  reasoning, errors) into the app's chat, with Stop cancelling the CLI process.
- **Model catalog** comes from the signed-in CLI (no key, no hardcoded list).
- **Reasoning effort** (`lite` / `normal` / `max`) is passed to the run.
- **Skills** (`~/.antigem_freebuff/skills/<name>/SKILL.md`) and **MCP servers**
  (`~/.antigem_freebuff/mcp.json`) are read by the CLI's own loader.
- **Chat commands**: `/help`, `/new`, `/stop`, `/models`, `/model`, `/effort`,
  `/workspace`, `/status`, `/skills`, `/connect`.

## Gaps you should know about

1. **Nothing has run on a phone.** The CLI bundle is built and driven end to end
   here (a real `freebuff.com` sign-in URL through host → CLI), but no phone, no
   arm64 device and no signed-in account exist in this environment. The first
   turn, the session admission, the Android Node runtime and the browser intent
   are unproven on hardware.
2. **No per-command approval in CLI mode.** Upstream's CLI is an agentic client:
   its tools run in the working folder without asking. The earlier key-based SDK
   path had an Allow/Deny handshake for terminal commands; the CLI path does not
   add one. The turn is confined to the workspace folder you choose, but the agent
   can still modify files there. Keep the workspace to a folder you are willing to
   let an agent change.
3. **Ad surfaces are not rendered.** Freebuff's free tier is ad-supported; the
   CLI's ads are part of its terminal UI, and the headless entry does not draw
   them. Session admission and every server-side limit still apply, but the
   in-app ad panel a terminal user sees has no equivalent yet. This is the next
   thing to add for parity with the CLI's own client.
4. **One turn at a time**, one process per turn: a turn spawns the CLI, and the
   conversation continues from the state file the CLI wrote.
5. **APK size.** The CLI package adds ~1.1 MB compressed; the runtime host still
   adds ~26 MB.
6. **Chroot mode** (`LocalServerManager` chroot path) does not get the runtime or
   the CLI: the app's files are not the chroot's. It reports "not installed".
7. **Jarvis refuses to drive Freebuff** rather than silently using another agent.
8. **English only** for the settings page, agent labels and command answers.

## Upstream constraints

1. **Headless support is not upstream.** Freebuff's own issue #947 asks for
   `--print`/stream-json and does not have it yet; the CLI is a TUI with no
   scriptable mode. This repo's headless entry is a fork, not an upstream
   feature, and must be rebuilt against each upstream snapshot it targets
   (`FREEBUFF_CLI_COMMIT`, `freebuff_cli/build.sh`).
2. **Free mode belongs to the CLI's session protocol.** The session admission
   headers, catalog protocol version and device-key signature all come from the
   CLI source; if Freebuff changes them, the fork must be updated. This is why the
   CLI build is pinned to a commit rather than tracking `main`.
3. **The paid/key path** (`apiKey` → published `@codebuff/sdk`, `src/runner.mjs`)
   remains available and unchanged, for a developer key the user creates
   themselves.

## What has and has not been verified

- **Verified here:** the CLI bundle builds from the pinned commit; `status`,
  `login` (real `https://freebuff.com/login?auth_code=…` URL and polling) and the
  NDJSON protocol; the runtime host routes and run stream with the real CLI
  (20 Node tests, plus a manual host→CLI run that returned a real sign-in URL).
- **Not verified:** completing a sign-in (needs an account), a real agent turn
  (needs a session), the Kotlin compile (CI compiles it) and anything on an
  Android device.
