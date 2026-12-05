# Authentication: the Freebuff CLI's browser sign-in

## What the integration actually does

The app runs **Freebuff's own CLI** (`freebuff`, Apache-2.0 source, built by this
repo with one added headless entry). You sign in once, in your browser, on
Freebuff's own login page. Nothing else is required: no API key is typed into
AntiGem, and the app never sees your password or your session token.

The flow, end to end:

1. `POST https://freebuff.com/api/auth/cli/code` (the CLI's own call) returns a
   browser `loginUrl` and an expiry. The CLI prints it; the host hands the URL to
   the app, which opens it in the phone's browser.
2. You approve the sign-in on freebuff.com.
3. The CLI polls `POST /api/auth/cli/status` and receives the account, including
   its device-OAuth `authToken`.
4. The CLI writes that token to **its own credential store**
   (`$HOME/.config/manicode/credentials.json`, or the OS keychain where it has
   one). AntiGem never reads it and never stores it.
5. Every later launch reuses that session. `logout` deletes it (`POST
   /api/auth/cli/logout`).

Because the token stays in the CLI's store, the official `freebuff` CLI installed
from npm and AntiGem's bundled copy share the same account. Signing in from a
terminal and then opening AntiGem (or the reverse) does not ask twice.

## Why this shape

Freebuff's free tier is ad-supported and enforced per account/session by the
server (daily session admission, country/VPN checks, model availability). The
repository has no public third-party OAuth or device-code grant; the CLI's
sign-in *is* the supported way a user account reaches Freebuff's free engine.
Reusing that client — rather than reimplementing its admission, model catalog or
device-signature headers — is the only honest integration: AntiGem is not
impersonating a different client, and every server-side rule (sessions, limits,
ads policy) keeps applying.

The integration therefore **does not**:

- scrape cookies, or copy a token out of the CLI's store into the app,
- call the CLI's sign-in endpoints from a different client,
- fake the CLI's device signature or user agent,
- bypass the free-tier session limits or ad surfaces.

## The CLI is part of the product

`freebuff_cli/build.sh` checks out Freebuff's Apache-2.0 source at a pinned
commit, adds `freebuff_cli/headless.ts` (the single file this fork adds), and
bundles it for Node into `app/src/main/assets/freebuff_cli.zip`. The app unpacks
that package into its Linux environment and runs it with the environment's Node.js.
The LICENSE and NOTICE of the upstream project ship next to it.

## BYOK (optional)

An API key you create yourself at freebuff.com → Account → Developer API can still
be pasted in Settings and used through the published SDK (`/v1/account/verify`,
`/v1/models` and `/v1/runs` with `apiKey`). That path is the paid/key-based one
and is not needed for the free browser sign-in above.

## Storage and lifecycle

- Session token: **Freebuff CLI's own store only** (`~/.config/manicode`).
- AntiGem stores only the account email and a signed-in flag for the Settings row.
- `logout` in Settings runs the CLI's `logout`, which deletes the session.
