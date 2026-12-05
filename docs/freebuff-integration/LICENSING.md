# Licensing and distribution

## Upstream licenses

| Component | License | Obligations |
| --- | --- | --- |
| AntiGem | GPL-3.0 | The combined application stays GPL-3.0; source must be offered to anyone who receives the APK. |
| Freebuff / Codebuff | Apache-2.0 (`LICENSE`, `NOTICE`) | Keep the license and `NOTICE`, state changes, and do not use the project's trademarks as your own. |
| `@codebuff/sdk` (npm 0.10.7) | Apache-2.0 | Same as above; the package is redistributed inside the app's Linux environment. |

Apache-2.0 is compatible with GPL-3.0 (GPLv3 §7 / Apache §3 permit combining; the Apache terms
add no restriction that conflicts with GPLv3). The result is distributed as GPL-3.0 with the
Freebuff notices retained.

## What this repository does about it

- `freebuff_host/NOTICE` reproduces Freebuff's `NOTICE` and states what the host is and what was
  changed (a new transport and agent-request layer around the unmodified SDK).
- `freebuff_cli/` carries Freebuff's `LICENSE` and `NOTICE` plus a statement of changes
  (`freebuff_cli/NOTICE.md`): the only added file is `headless.ts`; the CLI is otherwise built
  unmodified from the pinned upstream commit. That bundle is redistributed inside the APK
  (`assets/freebuff_cli.zip`), so these notices ship with the app.
- `freebuff_host/package.json` declares `GPL-3.0-or-later` for the host code itself (it is part of
  AntiGem) and depends on the Apache-2.0 SDK.
- No Freebuff source file is copied into AntiGem except the new `freebuff_cli/headless.ts`. The
  CLI is built from a checkout at build time (CI), and the SDK is consumed as the published npm
  package, so upstream copyright headers stay intact.
- No credentials, cookies, API keys or `~/.config/manicode` content is bundled or committed.
- Model names, badges and prices are fetched at runtime from Freebuff, never baked into the app.

## Before publishing an APK

1. Ship `freebuff_host/`'s `LICENSE` (GPL-3.0, inherited from AntiGem) and `NOTICE`
   (Codebuff attribution) inside the app or its download page.
2. Publish the modified AntiGem source for the exact tag you release (GPLv3 §6).
3. Freebuff's free tier belongs to the user's own account: the integration signs that account in
   through Freebuff's own browser flow and keeps the session in the CLI's own store. Do not
   describe it as an API-level entitlement, and keep Freebuff's terms for that account.
4. If you later bundle the `@codebuff/sdk` tarball into the APK, include its `LICENSE` and
   `NOTICE` alongside it. Installing it at runtime from the npm registry avoids the question but
   requires network access on first use.
