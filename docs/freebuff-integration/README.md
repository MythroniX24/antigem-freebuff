# Freebuff in AntiGem — integration notes

This directory documents the Freebuff integration on branch `integration/freebuff` of
the AntiGem repository. It is written against two upstreams:

| Project | Source | License | Revision analysed |
| --- | --- | --- | --- |
| AntiGem | `github.com/Santoshkurmi/antigem` | GPL-3.0 | `master` at clone time (620 commits) |
| Freebuff / Codebuff | `github.com/CodebuffAI/freebuff` | Apache-2.0 | `main` at clone time (13,693 commits) |

## What was built

Three separately testable layers, the same split the request asked for:

1. **Account** — `data/agent/freebuff/FreebuffPreferences.kt`: connect a Freebuff
   account, seal its API key with Android Keystore, show status, disconnect.
2. **Model provider** — `data/agent/freebuff/FreebuffClient.kt` + the runtime host's
   catalog reader: the account's model list is fetched from Freebuff at request
   time. There is no compiled-in model list anywhere in this integration.
3. **Agent runtime** — `freebuff_host/` (Node, `@codebuff/sdk`) supervised by
   `agy_ide_bridge/pkg/freebuff`, and `data/agent/freebuff/FreebuffChatBackend.kt`
   on the Android side. The agent is the real Freebuff engine, not a chatbot
   replacement: multi-agent orchestration, file tools, terminal, code search and
   the SDK's streamed events all come from upstream.

See [ARCHITECTURE.md](ARCHITECTURE.md) for the data path, [AUTH.md](AUTH.md) for the
authentication decision, [LIMITATIONS.md](LIMITATIONS.md) for what is not done or
not verifiable here, [LICENSING.md](LICENSING.md) and
[BUILD_AND_INSTALL.md](BUILD_AND_INSTALL.md).

## Status at a glance

| Piece | State | Verified by |
| --- | --- | --- |
| Runtime host protocol (SSE, cancel, approvals, sessions, workspace) | Implemented | `freebuff_host` 12/12 tests |
| Bridge supervision + proxy | Implemented | `go test`, real bridge→host→freebuff.com run |
| Account storage (Keystore-sealed key, disconnect) | Implemented | Kotlin compile only |
| Catalog (dynamic, no hardcoded list) | Implemented | host tests with a fake backend; live 404 recorded |
| Chat backend (events → messages/tool cards) | Implemented | Kotlin compile only |
| Settings UI section | **Not implemented** | — |
| Model picker integration | **Partial**: catalog/flow exist, picker not wired | — |
| APK build / on-device run | **Not done here** | — |
| Freebuff free-tier model access from a third-party app | **Blocked by upstream** | See [AUTH.md](AUTH.md) and [LIMITATIONS.md](LIMITATIONS.md) |
