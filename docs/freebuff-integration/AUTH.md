# Authentication: what is supported, and what this integration does

## What Freebuff ships

From the source (`cli/src/login/`, `sdk/src/credentials.ts`, `common/src/util/credentials.ts`):

- `POST /api/auth/cli/code` — begins a sign-in: browser URL + `fingerprintHash` + expiry.
- `POST /api/auth/cli/status` — polled until the browser approves; returns the user, including
  `authToken`.
- `POST /api/auth/cli/logout` — ends the session.
- Credentials are written to `~/.config/manicode/credentials.json`.

There is **no OAuth client registration, no PKCE redirect, and no device-code grant documented
for third-party applications**. The CLI flow is Freebuff's own first-party sign-in, and the
model paths on top of it are additionally bound to a per-install Ed25519 device key
(`/api/v1/freebuff/device-keys`, `x-freebuff-device-*` headers). Nothing in the repository
states that another application may present itself as that client.

The repository does document an external, credential-based path: the developer API at
`https://freebuff.com/api/v1/paid`, OpenAI-compatible, with a key the account owner creates at
`https://freebuff.com/account/api` (`common/src/templates/guidance.ts`), and the published
Apache-2.0 `@codebuff/sdk`, whose documented embedding takes an API key.

## Decision

The integration's account connection is **"Connect Freebuff account" with an API key created in
the user's own Freebuff account**, verified against Freebuff before it is stored. It does not:

- scrape cookies or reuse another app's tokens,
- call the CLI sign-in endpoints from a different client,
- sign requests as a first-party install,
- claim Freebuff's free-tier entitlements.

This is a real limitation of the upstream product, not a shortcut: the free, no-key tier is
delivered to Freebuff's own applications, and there is no public API for a third-party client to
receive it. If Freebuff later publishes an OAuth/device-code grant for embedders, the shape of
`FreebuffPreferences` + `FreebuffClient` does not change — only the token acquisition step does.

## Storage and lifecycle

- The key is sealed with AES-256-GCM by a non-exportable Android Keystore key
  (`FreebuffPreferences.AccountKeyStore`); SharedPreferences holds only `iv:ciphertext`.
- The key is supplied per request to the loopback bridge; the runtime host never persists it,
  and no log line contains it.
- `disconnect()` deletes the sealed blob and the email; the runtime's stored run state is
  deleted with the conversation (`DELETE /v1/sessions/{id}`).
- A key that the Keystore can no longer open (a restored backup) is treated as "no account"
  rather than an error loop.
- Verification is one request; a 401/403 from Freebuff is reported as a bad key, a network
  failure as "could not reach Freebuff", and nothing is stored until verification succeeds.
- Concurrent connects are prevented by the settings flow awaiting the single in-flight call;
  the runtime itself refuses a second run in the same conversation
  (`/v1/runs` → 400 while a run is active).
