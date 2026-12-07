# Build and install

## CLI updates

The Freebuff CLI is pinned to a commit in `freebuff_cli/build.sh`
(`FREEBUFF_COMMIT`). To pick up an upstream update:

1. Edit `FREEBUFF_COMMIT` in `freebuff_cli/build.sh`.
2. Run `freebuff_cli/build.sh` locally to regenerate `freebuff_cli.zip`.
3. Rebuild the APK. Both packages (the host zip and the CLI zip) are stamped
   with their own SHA-256 plus the version name, so a rebuilt zip replaces the
   installed one even when `versionName` was not bumped.
4. Installing that APK is enough: opening a Freebuff chat compares both stamps
   and reinstalls the runtime (restarting the local server so the new host
   code is the one running). Settings → Freebuff → "Reinstall / update
   runtime" does the same on demand.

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

### A free session belongs to the account, not to a chat

Free mode admits **one** session per account, and it stays active for an hour
even while idle. A second admission on a different model is refused with
`model_locked` (HTTP 409), which older headless builds reported verbatim as
"Freebuff could not start a session (model_locked)" — the sign-in and the model
catalog still worked, so it looked like the chat was broken.

`headless.ts` now does what the TUI does on every turn:

1. Read the account's live session (`GET /api/v1/freebuff/session`): first with
   the conversation's own instance id, then without one, so a session another
   run (or a previous install) left behind is found too.
2. Reuse it when the turn has no pinned model, or when it already runs the
   pinned one.
3. Otherwise end it (`DELETE`, the deliberate model-switch flow) and admit the
   picked model.
4. If the POST still races into `model_locked`, read the live session again,
   end it and retry once. A `model_unavailable` answer falls back once to the
   catalog's fallback model; a spent daily limit or a paused purchase does not.

The host turns every remaining refusal status into a sentence with the next
step (`freebuff_host/src/cli.mjs`, `sessionFailureMessage`).

### The CLI's project root exists twice in the bundle

The headless entry imports `cli/src/project-files.ts` by relative path, and a
second copy of the same file is reached through the workspace's package path
(`@codebuff/cli`). Bun bundles them as two independent modules with two
`projectRoot` variables. The entry's `setProjectRoot(cwd)` filled one copy;
the logger, the SDK client and the trace writer read the other, which stayed
`undefined`, so the first `getCodebuffClient()` threw
`Project root not set` — sign-in, the model catalog and the host all looked
fine, and the chat showed nothing.

`freebuff_cli/patch-project-root.mjs` runs in `build.sh` (on the pinned source)
and mirrors the root on `globalThis`, so either copy publishes it and either
copy can read it. It fails the build loudly if upstream's text no longer
matches, instead of silently shipping the two-copies bug again.

### Debug console (Settings → Freebuff)

The console exists so the phone itself can answer "why did the turn fail":

- **Checks** — packages and their stamps, Node version, workspace, host,
  sign-in, catalog, the CLI's own probe, one tiny turn.
- **CLI doctor** — `headless.js doctor --cwd …`, which reports the project
  root the CLI selected, whether its engine copy can read it
  (`projectRootShared`, `engineSeesRoot`), the credentials directory and the
  account's live session.
- **Host environment and log** — `/v1/debug/env` and `/v1/debug/log`: every CLI
  spawn, stderr line, session refusal and run failure with its stack.
- **App activity** — every turn event, approval and error this app saw.

"Copy all" puts the whole report on the clipboard for a bug report.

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
`freebuff_cli/headless.ts` to `cli/src/antigem/headless.ts`, applies
`freebuff_cli/patch-project-root.mjs` (the shared project root, above),
`bun install --frozen-lockfile`, regenerates the bundled agent definitions,
then `bun build --target=node` with the same `NEXT_PUBLIC_*` defines the
official release build uses.

Try the built CLI by hand (it needs no account for `status`/`login`):

```bash
mkdir -p /tmp/fbcli && unzip -o app/src/main/assets/freebuff_cli.zip -d /tmp/fbcli
node /tmp/fbcli/headless.js status     # {"type":"antigem_status","signedIn":false,...}
node /tmp/fbcli/headless.js doctor --cwd /tmp
# {"type":"antigem_doctor","projectRoot":"/tmp","projectRootShared":true,
#  "engineSeesRoot":true,...}  ← both must be true, or the root is not shared
node /tmp/fbcli/headless.js login      # prints the freebuff.com login URL, then polls
```

## 2. Run the host by hand

```bash
cd freebuff_host
npm ci                       # @codebuff/sdk for the key-based path, plus the tests
npm test                     # 23 tests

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
