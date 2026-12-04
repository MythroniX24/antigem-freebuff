# Pending: register the Freebuff agent

`FreebuffChatBackend.kt` here implements `ai.antigem.data.agent.AgentChatBackend` for the
Freebuff runtime. It is not in the app's source set because registering it is a cross-cutting
change that could not be compiled in the environment where it was written.

## To apply it

1. Move the file to
   `app/src/main/java/ai/antigem/data/agent/freebuff/FreebuffChatBackend.kt`.
2. Add `FREEBUFF` to `domain/model/AgentKind.kt` (before `LOCAL`, which must stay last).
3. Add `AgentKind.FREEBUFF -> v[6]` to `ChatViewModel.byAgent` and give it a seventh
   `StateFlow` argument (the file already assumes the 7-way `combine(listOf(...))` form shown in
   the integration notes).
4. Add branches to every exhaustive `when` over `AgentKind` — the compiler lists them; there are
   59 `AgentKind.DSH ->` sites in this tree, most of which want "same as DSH" behaviour or a
   label/icon.
5. In `ChatViewModel`: instantiate the backend, include it in `byAgent`, `dispatch`,
   `stopStreaming`, `startNewChat`, `selectConversation`, and `applyAgents` (start/stop).
6. Add `--no-freebuff` to `AgentPreferences.bridgeFlags()` — the bridge already accepts it.
7. Build the settings section (connect → `connect(key)`, status → `runtime`, models →
   `availableModels`, sign out → `disconnect()`) and the chat's approval card
   (`pendingApprovals` / `answerApproval`).

Then `./gradlew :app:compileDebugKotlin` on a machine with at least 8 GB of RAM.
