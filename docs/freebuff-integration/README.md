# Freebuff in AntiGem — integration notes

This directory documents the Freebuff integration on branch `integration/freebuff`
of the AntiGem repository, built against two upstreams:

| Project | Source | License | Revision |
| --- | --- | --- | --- |
| AntiGem | `github.com/Santoshkurmi/antigem` | GPL-3.0 | `master` at clone time |
| Freebuff / Codebuff | `github.com/CodebuffAI/freebuff` | Apache-2.0 | `ce0f936` (pinned in `freebuff_cli/build.sh`) |

## What was built

You sign in to Freebuff **in your browser**, and Freebuff's own CLI — shipped in
the APK as a package and run on the phone's Node.js — does the rest:

1. **Account** — Settings → Freebuff → *Sign in with Freebuff*. The CLI issues
   Freebuff's real login URL; the browser opens it; the CLI stores the session in
   its own credential store. AntiGem never sees the token.
2. **Model provider** — the signed-in CLI's catalog (`/v1/models` through the
   host). No compiled-in model list.
3. **Agent runtime** — the CLI's own free-mode session admission and agent engine,
   driven headlessly (`freebuff_cli/headless.ts`) and streamed as NDJSON. The host
   (`freebuff_host/`) forwards it as SSE; the Go bridge supervises the host;
   `FreebuffChatBackend` renders it in AntiGem's chat.

See [ARCHITECTURE.md](ARCHITECTURE.md), [AUTH.md](AUTH.md),
[LIMITATIONS.md](LIMITATIONS.md), [BUILD_AND_INSTALL.md](BUILD_AND_INSTALL.md),
[LICENSING.md](LICENSING.md) and [TEST_REPORT.md](TEST_REPORT.md).

## Status at a glance

| Piece | State | Verified by |
| --- | --- | --- |
| Freebuff CLI package (headless build) | Implemented | built from `ce0f936`; `status` and `login` run under Node |
| Browser sign-in | Implemented | host → CLI returns a real `freebuff.com/login?auth_code=…` URL |
| CLI-run turns (no API key) | Implemented | host tests with a stub CLI; real turn needs an account |
| Runtime host (SSE, cancel, sessions, workspace) | Implemented | `freebuff_host` 20/20 tests |
| Bridge supervision + proxy | Implemented | `go test`, real bridge→host run |
| Sign-in / install / model / effort / skills / MCP UI | Implemented | compiled by CI |
| APK build | GitHub Actions | `.github/workflows/freebuff-apk.yml` |
| On-device run | **Not done here** (no device, no account) | — |
