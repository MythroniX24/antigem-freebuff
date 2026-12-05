# Applied: the Freebuff agent is registered in the app

This folder is kept for history. The file that used to live here
(`FreebuffChatBackend.kt`) now sits in the app's own source set at
`app/src/main/java/ai/antigem/data/agent/freebuff/FreebuffChatBackend.kt` and is wired into
`ChatViewModel` / `ChatScreen` / `SettingsDialog`.

The steps this note used to list have been done:

1. `AgentKind.FREEBUFF` added (before `LOCAL`, which stays last).
2. Backend constructed in `ChatViewModel` (`freebuffBackend`, `freebuffPrefs`).
3. `byAgent` grew a seventh flow, and every chat action (send, stop, select, delete, rename,
   archive, model, load messages) dispatches to the Freebuff backend.
4. Every exhaustive `when` over `AgentKind` has a `FREEBUFF` branch (same-as-DSH where the agent
   has no special case, its own where it does).
5. The bridge is started with `--no-freebuff` unless the agent is enabled.
6. Settings → Freebuff connects an API key, shows the runtime, reads the model catalog, signs out;
   the chat shows an allow/deny card when the runtime asks to run a command.

What is still missing is listed in `../LIMITATIONS.md`.
