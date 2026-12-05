# Test report

Run in a Linux sandbox: Node 24.22.1, Go 1.23.5 (toolchain auto-upgraded to 1.26.5 by `go.mod`),
JDK 17, Android SDK platform 37.1 / build-tools 36, 4 GB RAM, 2 vCPU.

## Runtime host — `freebuff_host`

```
cd freebuff_host && node --test test/server.test.mjs
ℹ tests 14
ℹ pass 14
ℹ fail 0
```

Covered: health without a token; every other route needs the bridge token; account verification
returns the account; a refused key is `auth_failed`; the catalog is read from the backend with
handles and `supportsModelSelection`; a run streams `run_started → agent_event×2 → run_state →
run_finished` and persists its state; the next turn receives the previous `RunState`; a `cwd`
outside the allowed roots is 403; cancellation aborts and keeps the old state; an approval reaches
the caller and allows the tool when accepted; session delete; a sibling directory with the same
prefix is refused; a turn carries the chosen effort (cost mode), the skills folder and the MCP
servers from `mcp.json`; an unknown effort falls back to the engine default.

Not covered: the real SDK runner (`src/runner.mjs`). It needs a Freebuff API key, which this
environment does not have. The event mapping it forwards is tested at the protocol level with the
injected runner; the SDK call itself is unverified.

## Go bridge — `agy_ide_bridge/pkg/freebuff`

```
go vet ./pkg/freebuff/     # clean
go test ./pkg/freebuff/    # ok
```

Covered: disabled mode answers 503 with `disabled:true`; status reports a missing host as
unavailable; the proxy keeps the sub-path, adds the host token and relays a streaming body;
`resolveHostDir` finds `src/index.mjs`; an unreachable upstream is 502.

`go build ./...` succeeds for the whole bridge with the new package wired into `main.go`.

### End-to-end, real processes

`/tmp/antigem-bridge2` (real Go server, `--no-hub --no-claude --no-opencode --no-codex --no-dsh`)
was started against the real `freebuff_host`:

```
POST /api/freebuff/start
{"status":{"available":true,"running":true,"starting":false,"port":56733,
           "node":"/usr/local/bin/node",
           "logs":["freebuff-host ready on 127.0.0.1:56733"]},"success":true}

GET /api/freebuff/health   → {"ok":true,"version":"0.1.0","runs":0}

POST /api/freebuff/v1/models {"apiKey":"bad"}
{"error":"Freebuff did not return a model list (catalog: HTTP 404; openai: HTTP 404).",
 "code":"catalog_unavailable"}
```

That last line is the honest end state without credentials: the request really left the sandbox
for `freebuff.com`, and those endpoints answered 404 to an unauthenticated caller. No fake model
list is produced.

## Kotlin / Android

- The Kotlin is compiled by CI, not here: `.github/workflows/freebuff-apk.yml` runs
  `:app:assembleDebug` on a GitHub runner, and a green run means the whole app (including the
  Freebuff agent, its settings page and the runtime bundle) compiled and an APK was produced.
- This sandbox's 4 GB could not compile the app (the Kotlin daemon was OOM-killed at 1.7 / 2.3 /
  2.8 GB heaps), which is why the CI job is the compiler of record.
- No physical device was used: none exists in this environment.

## What must be tested on a real device

1. First use: Settings → Freebuff → Install runtime (unpacks the host, apt-installs Node.js).
2. A live Freebuff API key: verify, catalog, one multi-agent task, approval, cancel, restart.
3. `/help`, `/model`, `/effort`, `/workspace`, `/status`, `/skills`.
4. A skill in `~/.antigem_freebuff/skills/<name>/SKILL.md` and an MCP server in
   `~/.antigem_freebuff/mcp.json`, both reaching the agent.
5. Restart the app mid-conversation: the transcript and the runtime's run state survive.
