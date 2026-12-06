# Build and install

## CLI updates

The Freebuff CLI is pinned to a commit in `freebuff_cli/build.sh`
(`FREEBUFF_COMMIT`). To pick up an upstream update:

1. Edit `FREEBUFF_COMMIT` in `freebuff_cli/build.sh`.
2. Run `freebuff_cli/build.sh` locally to regenerate `freebuff_cli.zip`.
3. Rebuild the APK. The CLI install is stamped with the bundled package's own
   SHA-256 plus the version name, so a rebuilt zip replaces the package on the
   phone even when `versionName` was not bumped (the host is still stamped with
   the version name alone).
4. On the phone, Settings → Freebuff → "Reinstall / update runtime" pulls the
   bundled versions immediately (no app update needed for the host, but the CLI
   zip must already be in the APK's assets).

The CLI reports its own version in `status` (shown as "CLI version" in Settings).

### The API origin matters: `www.codebuff.com`, not `codebuff.com`

The build pins `process.env.NEXT_PUBLIC_CODEBUFF_APP_URL`, which is the origin
the CLI's session calls go to. It must be `https://www.codebuff.com`: the bare
`codebuff.com` answers a 301 to `www`, and because `fetch` re-issues a redirected
POST as a GET, free-mode admission (`POST /api/v1/freebuff/session/admission`)
arrived as a GET and came back 405. The CLI reads 404/405 on that POST as "this
server cannot resume your session" and every turn failed with the message
"This server cannot safely start or resume your session yet …". Model-catalog
reads were unaffected — GETs follow the redirect — which is why the picker
loaded while no reply ever arrived.

## What runs where

- **Freebuff CLI** (`freebuff_cli/`): upstream's Apache-2.0 source at a pinned
  commit plus `headless.ts`. Built to a single Node bundle and packed into
  `app/src/main/assets/freebuff_cli.zip`.
- **Runtime host** (`freebuff_host/`): Node.js 22+; it spawns the CLI and exposes
  the bridge's HTTP/SSE surface.
- **Bridge** (`agy_ide_bridge/`): unchanged Go build; `pkg/freebuff` supervises
  the host.
- **App**: Gradle packs `freebuff_host.zip`; `FreebuffRuntime` unpacks both zips
  on the phone on first use and installs Node.js from the Linux environment's
  package repository when it is missing.

## 1. Build the CLI package

Needs [Bun](https://bun.sh) (the upstream CLI is a Bun workspace) and `zip`.

```bash
FREEBUFF_CLI_COMMIT=ce0f936 freebuff_cli/build.sh
# → app/src/main/assets/freebuff_cli.zip (~1.1 MB)
```

What it does: clones `CodebuffAI/freebuff` at the pinned commit, copies
`freebuff_cli/headless.ts` to `cli/src/antigem/headless.ts`, `bun install
--frozen-lockfile`, regenerates the bundled agent definitions, then
`bun build --target=node` with the same `NEXT_PUBLIC_*` defines the official
release build uses.

Try the built CLI by hand (it needs no account for `status`/`login`):

```bash
mkdir -p /tmp/fbcli && unzip -o app/src/main/assets/freebuff_cli.zip -d /tmp/fbcli
node /tmp/fbcli/headless.js status     # {"type":"antigem_status","signedIn":false,...}
node /tmp/fbcli/headless.js login      # prints the freebuff.com login URL, then polls
```

## 2. Run the host by hand

```bash
cd freebuff_host
npm ci                       # @codebuff/sdk for the key-based path, plus the tests
npm test                     # 20 tests

node src/index.mjs --port 8765 --token "$(openssl rand -hex 24)" \
  --workspace /path/to/projects \
  --state-dir "$HOME/.antigem_freebuff/sessions" \
  --cli-dir /tmp/fbcli
```

```bash
curl -s -H "x-antigem-token: <token>" http://127.0.0.1:8765/v1/auth/status
curl -s -H "x-antigem-token: <token>" -H 'content-type: application/json' \
  -d '{}' http://127.0.0.1:8765/v1/auth/login
# {"url":"https://freebuff.com/login?auth_code=…","expiresAt":…,"running":true}
```

A run with no `apiKey` uses the CLI:

```bash
curl -N -H "x-antigem-token: <token>" -H 'content-type: application/json' \
  -d '{"sessionId":"chat-1","prompt":"list the files here","cwd":"/path/to/projects/project"}' \
  http://127.0.0.1:8765/v1/runs
```

## 3. Build the bridge

```bash
cd agy_ide_bridge
go vet ./pkg/freebuff/ && go test ./pkg/freebuff/ && go build -o antigem-bridge .
```

## 4. Build the APK (GitHub Actions)

The APK is built by `.github/workflows/freebuff-apk.yml` on every push to
`main` / `integration/freebuff` and on `workflow_dispatch`. It runs the bridge
and host tests, installs Bun, runs `freebuff_cli/build.sh`, and then
`:app:assembleDebug`. The artifact is `antigem-freebuff-debug-apk` (Actions →
the run → Artifacts), and a `v*` tag also attaches it to a Release.

The workflow needs no Freebuff credentials: building the CLI and the APK never
signs in.

## 5. Install on the phone

1. Install the APK.
2. Settings → Linux environment: install it if it is not there yet (Termux
   bootstrap; this is where Node.js comes from).
3. Settings → Agents: enable Freebuff.
4. Settings → Freebuff → **Install runtime** (unpacks the host and the CLI, then
   `apt-get install nodejs` once).
5. Settings → Freebuff → **Sign in with Freebuff**: the browser opens
   freebuff.com; approve the sign-in; the app reports the account email.
6. Open a Freebuff chat and send a message.
