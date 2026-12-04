# AntiGem + Freebuff

An [AntiGem](https://github.com/Santoshkurmi/antigem) fork that integrates Freebuff:
a native account connection, a server-driven model catalog, and Freebuff's own agent
runtime (`@codebuff/sdk`) running inside AntiGem's Linux environment.

AntiGem is GPL-3.0. Codebuff/Freebuff is Apache-2.0; its notices and license are kept
(`freebuff_host/NOTICE`).

## Repository status

The integration work lives on the `integration/freebuff` branch of the development
tree and is pushed here as `main`. Until that push lands, this file is the only
content in the repository.

What the integration adds:

- `freebuff_host/` — Freebuff's official runtime behind a JSON + Server-Sent Events
  API: runs, streamed engine events, cancellation, per-conversation run state,
  workspace confinement, and denial-by-default approval of terminal commands.
- `agy_ide_bridge/pkg/freebuff/` — Go supervisor that starts the host on a loopback
  port, waits for health, relays SSE, restarts it after a crash and stops it on
  shutdown (`--no-freebuff`, `--freebuff-host`, `--freebuff-node`).
- `app/src/main/java/ai/antigem/data/agent/freebuff/` — Keystore-sealed account,
  catalog client, SSE client and transcript store.
- `docs/freebuff-integration/` — architecture, auth decision, licensing, build
  instructions, test report, and the limitations (including what is not done).

## Builds (GitHub Actions)

`.github/workflows/freebuff-apk.yml` runs on every push, pull request and manual
dispatch:

1. **test** — `go vet` + `go test` on the bridge supervisor, then `npm ci` and the
   runtime host's protocol tests on Node 22.
2. **apk** — checks out the tree with the `termux-am` submodule, sets up Java 21, Go
   and Gradle, builds `:app:assembleDebug`, and uploads
   `AntiGem-Freebuff-<version>-debug.apk` as an artifact.

A `v*` tag also attaches that APK to a GitHub Release.

## Install the APK

1. Open **Actions → Build APK → the newest successful run**.
2. Download **antigem-freebuff-debug-apk** and unzip it.
3. Allow installing unknown apps for your file manager/browser, open the APK and
   install. The debug build is signed with the standard Android debug key and
   installs over another debug build, not over a release-signed AntiGem.

Or, for a tag: **Releases → the tag → Assets → the APK**.

## Known limitations

Read `docs/freebuff-integration/LIMITATIONS.md` before expecting a finished feature.
In short: Freebuff has no public third-party sign-in and gates its free models to
its own signed clients, so the app connects with a Freebuff API key; the agent's
settings UI and registration are staged but not merged; file-tool confinement is
working-directory based until the SDK exposes a tool permission hook; and the
runtime has not yet been run on an Android device.
