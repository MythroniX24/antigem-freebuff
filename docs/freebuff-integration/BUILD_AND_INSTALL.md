# Build and install

## What runs where

- **Runtime host** (`freebuff_host/`): Node.js 22+ (or Bun) inside AntiGem's Linux environment.
  It needs `npm ci` once in that folder.
- **Bridge** (`agy_ide_bridge/`): unchanged Go build; the new `pkg/freebuff` is compiled in.
- **App**: unchanged Gradle build. The Kotlin provider lives in
  `app/src/main/java/ai/antigem/data/agent/freebuff/` and is not yet referenced by the UI (see
  [LIMITATIONS.md](LIMITATIONS.md)).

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

On the phone, install Node from the Termux environment the app already manages
(`pkg install nodejs`), then `npm ci` in the extracted `freebuff_host` directory.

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

## 3. Package the host into the app

Not automated in this change. Two options, both supported by `resolveHostDir` in the bridge:

- extract `freebuff_host/` (with `node_modules`) into the app's files directory and pass
  `--freebuff-host` when `LocalServerManager` starts the bridge; or
- place it beside the bridge binary (`freebuff_host/src/index.mjs`).

Then, in the app, the bridge answers `GET /api/freebuff/status` with
`{"available":true,...}`.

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
2. Connect the account (once the settings screen lands) and confirm the catalog is non-empty.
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
