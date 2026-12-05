# Test report

Run in a Linux sandbox: Node 24.22.1, Bun 1.4.5, Go 1.23.5 (toolchain upgraded by
`go.mod`), 4 GB RAM, 2 vCPU. No Freebuff account and no Android device exist here.

## The Freebuff CLI package

Built from the pinned upstream commit (`ce0f936`) by `freebuff_cli/build.sh`:

```
Bundled 988 modules
headless.js   5.83 MB (entry point) + 9 tree-sitter tag files
Wrote app/src/main/assets/freebuff_cli.zip (1.1M)
```

Smoke-tested with Node, isolated `HOME`:

```
$ node headless.js status
{"type":"antigem_status","version":"antigem-1","signedIn":false,"tokenSource":null,"user":null}

$ node headless.js login
{"type":"antigem_login_url","url":"https://freebuff.com/login?auth_code=sPIp3n7kbbqb5ILqGjts5A&cli_flow=5a99f421-…","expiresAt":1796485147028}
… polling (killed at 25 s, as expected)
[antigem] hardware fingerprint unavailable, using the legacy one: Fingerprint generation failed
```

The URL is issued by Freebuff's own login endpoint; the fallback line is the CLI's
own legacy fingerprint path (its hardware fingerprint needs a full Linux host and
is not required for login). Sign-in completion needs an account, so it is not
tested here.

## Runtime host — `freebuff_host`

```
$ npm test
ℹ tests 20
ℹ pass 20
ℹ fail 0
```

The 14 existing tests (key-based path) plus 6 new CLI-path tests: auth status from
the CLI, a browser sign-in URL returned and then reported signed-in, the catalog
with no API key, a keyless run streaming `run_started → agent_event →
run_finished`, sign-out, and a run without the CLI installed explaining how to
install it. The tests use a stub `headless.js`, so they test the host's spawn and
NDJSON/SSE wiring, not the CLI's network calls.

### End to end with the real CLI

The real host (`node src/index.mjs --cli-dir <unpacked freebuff_cli.zip>`)
driving the real CLI bundle:

```
GET  /v1/auth/status
{"installed":true,"signedIn":false,"user":null,"version":"antigem-1","cliInstalled":true}

POST /v1/auth/login
{"url":"https://freebuff.com/login?auth_code=IStK9g7QJlEEjYP4Dm_P3A&cli_flow=fd316c99-…",
 "expiresAt":1796486738827,"running":true}

GET  /v1/auth/login/status
{"running":true,"url":"https://freebuff.com/login?auth_code=IStK9g7QJlEEjYP4Dm_P3A&cli_flow=…",
 "signedIn":false,"user":null,"error":null}
```

That is the complete browser-sign-in path except the account approval itself.
A turn (`POST /v1/runs` with no key) reaches the CLI but stops at session
admission because there is no signed-in account; that path needs a real login.

## Go bridge — `agy_ide_bridge/pkg/freebuff`

```
go vet ./pkg/freebuff/     # clean
go test ./pkg/freebuff/    # ok
```

Covered: disabled mode 503; missing host reported as unavailable; proxy keeps the
sub-path, adds the host token and relays a streaming body; `resolveHostDir` finds
`src/index.mjs`; unreachable upstream is 502.

## Kotlin / Android

- Not compiled here: this sandbox cannot run the Android Kotlin compile, and the
  project builds the APK on GitHub Actions. A green
  `.github/workflows/freebuff-apk.yml` run is the compiler of record; it now also
  builds the CLI package before Gradle.
- Changes in this step: CLI install/unpack in `FreebuffRuntime`, browser sign-in
  in `FreebuffClient`/`FreebuffChatBackend`, the sign-in card in
  `FreebuffSettingsScreen`, and keyless run/catalog calls.
- No physical device was used: none exists in this environment.

## What must be tested on a real device

1. Install runtime → the CLI zip and host unpack; Node.js installs once.
2. Sign in → the browser opens freebuff.com, approval completes, the app shows
   the email; restart the app and it stays signed in; sign out clears it.
3. One real turn: streaming text, a tool call, Stop mid-turn, the next turn
   continuing the conversation.
4. Model picker after sign-in (the CLI's catalog), `/effort`, `/status`,
   `/skills`, and a skill/MCP entry reaching the agent.
