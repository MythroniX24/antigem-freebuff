# Test report

Run in a Linux sandbox: Node 24.22.1, Go 1.23.5 (toolchain auto-upgraded to 1.26.5 by `go.mod`),
JDK 17, Android SDK platform 37.1 / build-tools 36, 4 GB RAM, 2 vCPU.

## Runtime host — `freebuff_host`

```
cd freebuff_host && node --test test/server.test.mjs
ℹ tests 12
ℹ pass 12
ℹ fail 0
```

Covered: health without a token; every other route needs the bridge token; account verification
returns the account; a refused key is `auth_failed`; the catalog is read from the backend with
handles and `supportsModelSelection`; a run streams `run_started → agent_event×2 → run_state →
run_finished` and persists its state; the next turn receives the previous `RunState`; a `cwd`
outside the allowed roots is 403; cancellation aborts and keeps the old state; an approval reaches
the caller and allows the tool when accepted; session delete; a sibling directory with the same
prefix is refused.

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

- `:app:compileDebugKotlin` was attempted four times with different JVM settings
  (1.7 GB / 2.3 GB / 2.8 GB Gradle heap, Kotlin daemon and in-process strategies). Every run ended
  with either `java.lang.OutOfMemoryError: Java heap space` or the Gradle daemon being killed by
  the OS. **The Android code in this change has therefore not been compiled.**
- `:app:buildAgyIdeBridge` and `:app:checkVersionJson` ran and passed in those builds, which is
  how the Go package was exercised through Gradle too.
- No APK was produced and no physical device was used: neither exists in this environment.

## What must be tested on a real machine

1. Kotlin compile after applying `pending/FreebuffChatBackend.kt` and the `AgentKind` sweep.
2. Termux: Node 22 (and Bun) with `npm ci` in `freebuff_host` on arm64.
3. A live Freebuff API key: verify, catalog, one multi-agent task, approval, cancel, restart.
4. Android build + install + the same flows on the device.
