#!/usr/bin/env bash
# Builds the Freebuff CLI package AntiGem ships.
#
# It checks out Freebuff's own Apache-2.0 source at a pinned commit, adds the
# headless entry (headless.ts, the only file this fork adds), and bundles it for
# Node into app/src/main/assets/freebuff_cli.zip. The result is Freebuff's real
# login, model catalog and free-mode session code — only the terminal UI is
# replaced by NDJSON, which AntiGem renders in its own chat.
#
# Usage: freebuff_cli/build.sh [output-dir]     (default: app/src/main/assets)
#   FREEBUFF_CLI_COMMIT=<sha> to build another upstream snapshot.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT=${1:-"$ROOT/app/src/main/assets"}
COMMIT=${FREEBUFF_CLI_COMMIT:-ce0f936}
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

echo "Cloning Freebuff at $COMMIT…"
git clone --quiet --filter=blob:none https://github.com/CodebuffAI/freebuff.git "$WORK/src"
git -C "$WORK/src" checkout --quiet "$COMMIT"

mkdir -p "$WORK/src/cli/src/antigem"
cp "$ROOT/freebuff_cli/headless.ts" "$WORK/src/cli/src/antigem/headless.ts"

# The bundle contains cli/src/project-files.ts twice (the entry reaches it by
# relative path, the workspace package path reaches it again). Without this,
# the entry sets one copy's root while the logger and SDK read the other and
# throw "Project root not set" before the first turn starts.
echo "Patching the shared project root…"
bun "$ROOT/freebuff_cli/patch-project-root.mjs" "$WORK/src/cli/src/project-files.ts"

cd "$WORK/src"
echo "Installing the CLI's workspace…"
bun install --frozen-lockfile
(cd cli && bun run scripts/prebuild-agents.ts)

echo "Bundling the headless entry for Node…"
FREEBUFF_MODE=true bun build cli/src/antigem/headless.ts \
  --target=node \
  --outdir="$WORK/out" \
  --define process.env.NODE_ENV='"production"' \
  --define process.env.CODEBUFF_IS_BINARY='"false"' \
  --define process.env.CODEBUFF_CLI_VERSION='"0.2.38-antigem"' \
  --define process.env.FREEBUFF_MODE='"true"' \
  --define process.env.NEXT_PUBLIC_CB_ENVIRONMENT='"prod"' \
  --define process.env.NEXT_PUBLIC_CODEBUFF_APP_URL='"https://www.codebuff.com"' \
  --define process.env.NEXT_PUBLIC_SUPPORT_EMAIL='"support@freebuff.com"' \
  --define process.env.NEXT_PUBLIC_POSTHOG_API_KEY='"ci-not-a-key"' \
  --define process.env.NEXT_PUBLIC_POSTHOG_HOST_URL='"https://us.i.posthog.com"' \
  --define process.env.NEXT_PUBLIC_STRIPE_PUBLISHABLE_KEY='"ci-not-a-key"' \
  --define process.env.NEXT_PUBLIC_STRIPE_CUSTOMER_PORTAL='"https://billing.stripe.com/p/login/test"' \
  --define process.env.NEXT_PUBLIC_WEB_PORT='"3000"'

mkdir -p "$OUT"
rm -f "$OUT/freebuff_cli.zip"
(cd "$WORK/out" && zip -q -r "$OUT/freebuff_cli.zip" .)
echo "Wrote $OUT/freebuff_cli.zip ($(du -h "$OUT/freebuff_cli.zip" | cut -f1))"
