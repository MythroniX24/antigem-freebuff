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
- `freebuff_host/package.json` declares `GPL-3.0-or-later` for the host code itself (it is part of
  AntiGem) and depends on the Apache-2.0 SDK.
- No Freebuff source file was copied into AntiGem. The runtime is consumed as the published npm
  package, installed by the user's environment, so upstream copyright headers stay intact.
- No credentials, cookies, API keys or `~/.config/manicode` content is bundled or committed.
- Model names, badges and prices are fetched at runtime from Freebuff, never baked into the app.

## Before publishing an APK

1. Ship `freebuff_host/`'s `LICENSE` (GPL-3.0, inherited from AntiGem) and `NOTICE`
   (Codebuff attribution) inside the app or its download page.
2. Publish the modified AntiGem source for the exact tag you release (GPLv3 §6).
3. Do not advertise Freebuff's free tier as included: the integration uses the user's own
   Freebuff API key, and Freebuff's own terms govern that account.
4. If you later bundle the `@codebuff/sdk` tarball into the APK, include its `LICENSE` and
   `NOTICE` alongside it. Installing it at runtime from the npm registry avoids the question but
   requires network access on first use.
