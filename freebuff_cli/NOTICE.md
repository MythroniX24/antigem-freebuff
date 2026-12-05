# Freebuff CLI build — statement of changes

This directory contains the only file this repository adds to
[Freebuff](https://github.com/CodebuffAI/freebuff) (Apache-2.0), plus its license:
`LICENSE` and `NOTICE` are upstream's own files, unmodified.

**Added:** `headless.ts`, a non-interactive entry point. It is built into
`headless.js` (`bun build --target=node`) and packed as
`app/src/main/assets/freebuff_cli.zip`, which AntiGem unpacks and runs on the
phone's Node.js.

`headless.ts` adds commands (`login`, `logout`, `status`, `models`, `run`) that
print NDJSON. It calls the CLI's existing modules for everything substantive —
the browser login (`login/login-flow.ts`, `utils/auth.ts`), the free-mode session
admission (`utils/freebuff-session-api.ts`), the model catalog
(`utils/freebuff-model-catalog.ts`) and the agent run (`utils/codebuff-client.ts`,
`utils/create-run-config.ts`'s run options). No signing, session or billing rule
is reimplemented or bypassed; only the OpenTUI renderer is replaced.

**Not modified:** every other file in the upstream checkout used by
`build.sh`. The build pins the commit (`ce0f936` by default), so the changes are
reproducible with `freebuff_cli/build.sh`.

Build inputs and outputs contain no credentials: signing in happens at runtime,
on the user's own account, and the session is stored by the CLI in its own
credential store (`~/.config/manicode`).
