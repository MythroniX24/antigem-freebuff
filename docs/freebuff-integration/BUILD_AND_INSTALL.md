# Build and install

## What runs where

- **Runtime host** (`freebuff_host/`): Node.js 22+ (or Bun) inside AntiGem's Linux environment.
  It needs `npm ci` once in that folder.
- **Bridge** (`agy_ide_bridge/`): unchanged Go build; the new `pkg/freebuff` is compiled in.
- **App**: the Gradle build packs the runtime: the `bundleFreebuffRuntime` task zips
  `freebuff_host/` (sources + `node_modules`) into `assets/freebuff_host.zip`, and
  `FreebuffRuntime.kt` unpacks it on the phone on first use. CI installs the host's dependencies
  (`npm ci --omit=dev`) before Gradle runs.

## 1. Build the runtime host bundle

```bash
cd freebuff_host
npm ci                      # installs @codebuff/sdk@0.10.7 (Apache-2.0)
node --test test/server.test.mjs
```

Run it by hand to see the protocol (this is exactly what the bridge does):

```bash
node src/index.mjs --port 8765 --token "$(openssl rand -hex 24)" \
  --workspace /path/to/projects \
  --state-dir ~/.antigem_freebuff/sessions

curl -s -X POST -H "x-antigem-token: <same token>" \
  -H 'content-type: application/json' -d '{"apiKey":"YOUR_KEY"}' \
  http://127.0.0.1:8765/v1/models
```

On the phone nothing is downloaded: the host comes from the APK, and the app installs Node.js
itself (`apt-get install nodejs` in its Linux environment) the first time the runtime is needed.

## 2. Build the bridge

```bash
cd agy_ide_bridge
go vet ./... && go test ./pkg/freebuff/ && go build -o antigem-bridge .
```

`version.json` is copied into `agy_ide_bridge/pkg/buildinfo/` by the Gradle build; copy it there
yourself for a standalone `go build` (it is git-ignored).

The app starts the bridge with the Freebuff routes always on. To turn them off:
`--no-freebuff`. To point at an extracted host: `--freebuff-host /path/to/freebuff_host`, and to
choose the runtime: `--freebuff-node bun`.

## 3. The host inside the app

Automatic: `app/build.gradle.kts` bundles `freebuff_host.zip` from `freebuff_host/` (sources +
`node_modules`), `FreebuffRuntime.kt` unpacks it to `files/freebuff/host` (stamped with the build's
version name), and `LocalServerManager.resolveServerCommand` starts the bridge with
`--freebuff-host files/freebuff/host` (plus `--freebuff-node $PREFIX/bin/node` when it exists).
The host's own state, skills and MCP file live in `~/.antigem_freebuff/`.

After an install the bridge is restarted once so it picks up the flag; then the app answers
`GET /api/freebuff/status` with `{"available":true,...}`.

## 4. Build the app

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:compileDebugKotlin      # then assembleDebug / the flavour you ship
```

Requires ≥8 GB free RAM for the Kotlin compile; 4 GB is not enough (the compiler daemon is
killed, which is what happened in this environment).

## 5. Verify the installation on the device

1. `GET /api/freebuff/status` → `available: true`, then `running: true` after the first call.
2. Settings → Freebuff: install the runtime if it is not there, connect the account and confirm
   the catalog is non-empty.
3. Send a task; watch `agent_event` frames arrive as tool cards.
4. Stop mid-turn; confirm `run_finished {cancelled:true}` and that the previous run state was
   kept.
5. Kill the app; reopen; confirm the runtime restarts on the next request (the bridge restarts it
   lazily) and the conversation's transcript is still there.

## Environment quirks found here

- Gradle 9.6.1 + JDK 17 works; the wrapper downloads Gradle and the SDK platform itself.
- `:app:compileDebugKotlin` depends on `:app:buildAgyIdeBridge`, so `go` must be on `PATH` for
  any app build.
- `version.json` must exist in `agy_ide_bridge/pkg/buildinfo/` (the Gradle task `syncBridgeVersion`
  writes it).
