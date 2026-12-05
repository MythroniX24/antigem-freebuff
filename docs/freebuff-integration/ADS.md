# Freebuff ads in the AntiGem chat

Freebuff's free mode is funded by ads. The TUI renders them in its own
surface; AntiGem replaces that surface with its own chat, so the ads have to
be rendered by AntiGem instead. This is the plan for doing that without
bypassing Freebuff's session/ad rules.

## What exists today

- The CLI (`freebuff_cli/headless.ts`) already opens the real free session
  through `callFreebuffSession` and runs with `costMode: 'free'`. Freebuff's
  server-side ad/session bookkeeping therefore still applies to every turn;
  only the *display* of the ad is missing.
- The host (`freebuff_host/src/cli.mjs`) forwards every PrintModeEvent from the
  CLI as an `agent_event` SSE frame. It does not filter ad events.
- The app (`FreebuffChatBackend.applyAgentEvent`) maps known event types
  (`text`, `tool_call`, `tool_result`, …) and ignores unknown ones.

## Where ads come from

Freebuff emits ads as PrintModeEvents. The ones that matter for the chat
surface are (names to confirm against a captured run):

- `ad` / `advertisement` — an ad slot with a title, body, optional image URL
  and a click URL.
- `ad_impression` — the server recorded that the ad was shown.
- `ad_click` — the user opened the ad's link.

The exact field names are not yet pinned; the first implementation step is to
capture a real run's NDJSON and grep for these types.

## Rendering plan

1. **Capture.** Run one turn with `--prompt "hi"` against a signed-in CLI and
   save the stdout. Add a small `scripts/capture-ads.sh` that does this and
   prints only lines whose `type` contains "ad".
2. **Model.** Add a `FreebuffAd` data class (title, body, imageUrl, clickUrl,
   id) to `FreebuffChatBackend` and a `MutableStateFlow<List<FreebuffAd>>`
   (or per-message ad list) so the chat can observe it.
3. **Parse.** In `applyAgentEvent`, handle the ad event types:
   - on `ad` → append to the current assistant message's `ads` list and report
     the impression to the host (so Freebuff counts it).
   - on `ad_click` → open the URL in the phone browser (Intent.ACTION_VIEW).
4. **UI.** Render ads as a compact card below the assistant bubble (or in a
   side panel on wide screens): title, short body, optional image, "Open" button.
   Keep them visually distinct from the agent's own text so the user can tell
   them apart. Do not auto-open anything.
5. **Impression reporting.** The CLI already reports impressions server-side
   when the ad event is handled by the TUI; in headless mode that handler is
   skipped. Add a host route `POST /v1/ads/impression` (or reuse the CLI's
   own reporting by emitting a synthetic event) so Freebuff's counts stay
   accurate. Until that is wired, ads still display but impression counts may
   be under-reported — acceptable for a first pass, and documented in
   LIMITATIONS.md.
6. **Placement.** One ad per turn maximum in the chat list; overflow ads go
   to a "Sponsored" drawer section that the user can open. Never interrupt a
   streaming reply with an ad card; append after `finish`.

## Constraints

- Ads must never be injected into the agent's text or tool output.
- The user must always be able to distinguish an ad from the agent's answer.
- Clicking an ad opens the system browser; the app never proxies the click.
- When the account is on a paid tier, no ad cards are rendered (gate on the
  catalog's `premium`/tier field).

## Status

Not implemented yet. Tracked here so the chat surface work can be picked up
independently of the sign-in/CLI work.