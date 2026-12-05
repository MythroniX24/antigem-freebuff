package ai.antigem.data.agent.freebuff

import android.app.Application
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/** One action the Freebuff agent is waiting for the user to allow or deny. */
data class FreebuffApproval(
    val id: String,
    val title: String,
    val command: String,
    val cwd: String
)

/**
 * The Freebuff agent in AntiGem.
 *
 * Each turn is one `POST /api/freebuff/v1/runs` (see [FreebuffClient]); the
 * Freebuff engine's structured PrintModeEvents become this app's own
 * [ChatMessage] / [ToolCall] models, so the existing chat renders them. Tool
 * approvals the runtime asks for are exposed as [pendingApprovals] instead of
 * being auto-accepted, and a turn can be cancelled from the chat's Stop button.
 *
 * The account key lives in [FreebuffPreferences] (Keystore-sealed) and is sent
 * with each run over the loopback bridge; this backend never writes it anywhere.
 */
class FreebuffChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    val prefs: FreebuffPreferences = FreebuffPreferences.get(application),
    private val client: FreebuffClient = FreebuffClient()
) : AgentChatBackend {

    override val kind = AgentKind.FREEBUFF

    private val chats = FreebuffChatStore(application)

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    override val messages: StateFlow<List<ChatMessage>> = store.messages.asStateFlow()
    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()
    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    // --- the shapes the chat screen's per-agent plumbing reads (Freebuff has no quotas or queued messages) ---

    /** The models on offer (same list as [availableModels]; the model sheet reads this name for some agents). */
    val enabledModels: StateFlow<List<AiModel>> get() = _availableModels.asStateFlow()
    private val _quotas = MutableStateFlow<List<ai.antigem.domain.model.ModelQuota>>(emptyList())
    val quotas: StateFlow<List<ai.antigem.domain.model.ModelQuota>> = _quotas.asStateFlow()
    /** Freebuff runs one turn per chat: the chat counts as running while its turn streams. */
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isStreaming.asStateFlow()
    private val _isBackgroundActive = MutableStateFlow(false)
    val isCurrentChatBackgroundActive: StateFlow<Boolean> = _isBackgroundActive.asStateFlow()
    private val _queuedMessages = MutableStateFlow<List<ai.antigem.domain.model.QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<ai.antigem.domain.model.QueuedMessage>> = _queuedMessages.asStateFlow()
    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    /** The account's Freebuff models, from the server catalog (empty until loaded). */
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()
    private val _selectedModelId = MutableStateFlow(prefs.selectedModelId.value)
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()
    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()
    private val _catalogSource = MutableStateFlow<String?>(null)
    /** Where the list came from (`catalog` or `openai`), for the picker's subtitle. */
    val catalogSource: StateFlow<String?> = _catalogSource.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<FreebuffApproval>>(emptyList())
    /** Actions waiting for the user; the chat draws one card each. */
    val pendingApprovals: StateFlow<List<FreebuffApproval>> = _pendingApprovals.asStateFlow()

    private val _runtime = MutableStateFlow<FreebuffStatus?>(null)
    /** The bridge's report on the Freebuff runtime (installed, running, error). */
    val runtime: StateFlow<FreebuffStatus?> = _runtime.asStateFlow()

    private var turnJob: Job? = null
    private var openId: String? = null

    // ---------------------------------------------------------------- lifecycle

    /** Called when the Freebuff agent is enabled: load the history and the runtime's state. */
    fun start() {
        _conversations.value = chats.conversations()
        backendScope.launch { refreshRuntime() }
        if (prefs.connected.value) backendScope.launch { refreshModels() }
    }

    fun stop() {
        turnJob?.cancel()
        turnJob = null
        _isStreaming.value = false
    }

    /** Nothing to detach: a turn is one HTTP stream, held by [turnJob] alone. */
    fun detach() = Unit

    /** Nothing to warm up: the runtime starts with the server, and a run starts it if needed. */
    fun warmUp() = Unit

    /** Skills and slash commands are the runtime's own: nothing to refresh on this side. */
    fun refreshSkills() = Unit

    suspend fun refreshRuntime() {
        _runtime.value = runCatching { client.status() }.getOrNull()
    }

    /** Reads the model catalog for the connected account. */
    suspend fun refreshModels() {
        val key = prefs.apiKey() ?: run {
            _availableModels.value = emptyList()
            return
        }
        _isRefreshingModels.value = true
        try {
            val catalog = client.catalog(key)
            _catalogSource.value = catalog.source
            _availableModels.value = catalog.models.map { model ->
                AiModel(
                    id = model.key,
                    displayName = model.displayName,
                    description = listOfNotNull(model.tagline.ifBlank { null }, model.badges.joinToString(" · ").ifBlank { null })
                        .joinToString(" — "),
                    supportsImages = model.multimodal,
                    key = model.handle,
                    tier = if (model.premium) "Premium" else null
                )
            }
            // A model that the account can no longer use falls back to the agent's default.
            if (_availableModels.value.none { it.id == _selectedModelId.value }) {
                _selectedModelId.value = ""
                prefs.setSelectedModel("")
            }
            _conversationError.value = null
        } catch (e: Exception) {
            _availableModels.value = emptyList()
            _conversationError.value = e.message
        } finally {
            _isRefreshingModels.value = false
        }
    }

    /** Verifies a key and keeps it (Keystore-sealed) when Freebuff accepts it. */
    suspend fun connect(apiKey: String): Result<String?> = runCatching {
        val email = client.verify(apiKey)
        prefs.connect(apiKey, email)
        refreshModels()
        email
    }.onFailure { _conversationError.value = it.message }

    fun disconnect() {
        prefs.disconnect()
        _availableModels.value = emptyList()
        _selectedModelId.value = ""
        _catalogSource.value = null
    }

    /** Answers a pending action. */
    fun answerApproval(id: String, allow: Boolean) {
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.id == id }
        backendScope.launch { client.answerApproval(id, allow) }
    }

    fun selectModel(id: String) {
        _selectedModelId.value = id
        prefs.setSelectedModel(id)
    }

    // ------------------------------------------------------------------ chats

    override fun startNewChat() {
        val conversation = Conversation(
            id = "freebuff-" + UUID.randomUUID(),
            title = "New Chat",
            modelId = _selectedModelId.value,
            sessionId = UUID.randomUUID().toString(),
            workspaceUri = prefs.workspace.value,
            agent = AgentKind.FREEBUFF
        )
        openId = conversation.id
        store.currentConversation.value = conversation
        store.messages.value = emptyList()
        _conversationError.value = null
        _pendingApprovals.value = emptyList()
        _isStreaming.value = false
        _conversations.value = (listOf(conversation) + _conversations.value).distinctBy { it.id }
    }

    override fun selectConversation(id: String) {
        val conversation = _conversations.value.firstOrNull { it.id == id } ?: return
        openId = id
        store.currentConversation.value = conversation
        store.messages.value = chats.messages(id)
        _conversationError.value = null
        _pendingApprovals.value = emptyList()
        _isStreaming.value = false
    }

    override fun sendMessage(content: String) {
        if (turnJob?.isActive == true) return
        val key = prefs.apiKey()
        if (key == null) {
            _conversationError.value = "Connect your Freebuff account in Settings before sending a message."
            return
        }
        val conversation = store.currentConversation.value ?: run {
            startNewChat()
            store.currentConversation.value
        } ?: return
        val conversationId = conversation.id
        openId = conversationId

        val userMessage = ChatMessage(conversationId = conversationId, role = MessageRole.USER, content = content)
        var transcript = store.messages.value + userMessage
        val title = if (conversation.title == "New Chat") content.trim().take(48).ifBlank { "New Chat" } else conversation.title
        var updated = conversation.copy(title = title, updatedAt = System.currentTimeMillis(), isRunning = true, hasActivity = true)
        store.currentConversation.value = updated
        store.messages.value = transcript
        _conversations.value = _conversations.value.map { if (it.id == conversationId) updated else it }
        chats.save(updated, transcript)

        val assistantId = UUID.randomUUID().toString()
        var assistant = ChatMessage(
            id = assistantId,
            conversationId = conversationId,
            role = MessageRole.ASSISTANT,
            content = "",
            isStreaming = true,
            modelId = _selectedModelId.value.ifBlank { null }
        )
        transcript = transcript + assistant
        store.messages.value = transcript
        _isStreaming.value = true
        _conversationError.value = null

        val selected = _availableModels.value.firstOrNull { it.id == _selectedModelId.value }
        val modelHandle = selected?.key

        fun updateAssistant(block: (ChatMessage) -> ChatMessage) {
            assistant = block(assistant)
            transcript = transcript.map { if (it.id == assistantId) assistant else it }
            store.messages.value = transcript
        }

        turnJob = backendScope.launch {
            try {
                client.run(
                    sessionId = conversation.sessionId,
                    prompt = content,
                    apiKey = key,
                    model = modelHandle,
                    workspace = conversation.workspaceUri.ifBlank { prefs.workspace.value }
                ).collect { event ->
                    when (event) {
                        is FreebuffEvent.Started -> if (event.model != null) updateAssistant { it.copy(modelId = event.model) }
                        is FreebuffEvent.Agent -> applyAgentEvent(event.payload, assistantId, ::updateAssistant)
                        is FreebuffEvent.ApprovalRequested -> _pendingApprovals.value =
                            _pendingApprovals.value + FreebuffApproval(event.id, event.title, event.command, event.cwd)
                        is FreebuffEvent.ApprovalAnswered -> Unit
                        is FreebuffEvent.Finished -> updateAssistant { it.copy(isStreaming = false) }
                        is FreebuffEvent.Failed -> {
                            _conversationError.value = event.message
                            updateAssistant { it.copy(isStreaming = false) }
                        }
                        FreebuffEvent.Ignored -> Unit
                    }
                }
            } catch (e: Exception) {
                _conversationError.value = e.message ?: "The Freebuff turn failed."
            } finally {
                _isStreaming.value = false
                _pendingApprovals.value = emptyList()
                updateAssistant { it.copy(isStreaming = false) }
                val done = (store.currentConversation.value ?: updated).copy(isRunning = false, notFullyIdle = false)
                store.currentConversation.value = done
                _conversations.value = _conversations.value.map { if (it.id == done.id) done else it }
                chats.save(done, store.messages.value)
            }
        }
    }

    /** Maps one Freebuff PrintModeEvent onto the app's message model. */
    private fun applyAgentEvent(
        payload: JsonObject,
        assistantId: String,
        update: ((ChatMessage) -> ChatMessage) -> Unit
    ) {
        when (payload.string("type")) {
            "text" -> {
                val text = payload.string("text") ?: return
                update { it.copy(content = it.content + text) }
            }
            "tool_call" -> {
                val id = payload.string("toolCallId") ?: return
                val name = payload.string("toolName") ?: return
                val input = (payload["input"] as? JsonObject)
                val call = ToolCall(
                    id = id,
                    name = name,
                    toolType = toolTypeOf(name),
                    command = input?.let(::describeInput) ?: name,
                    status = "RUNNING"
                )
                update { message ->
                    if (message.toolCalls.any { it.id == id }) message
                    else message.copy(toolCalls = message.toolCalls + call)
                }
            }
            "tool_result" -> {
                val id = payload.string("toolCallId") ?: return
                val output = payload.string("output") ?: ""
                update { message ->
                    message.copy(toolCalls = message.toolCalls.map { call ->
                        if (call.id != id) call
                        else call.copy(status = if (output.startsWith("error", true)) "FAILED" else "SUCCESS", output = output)
                    })
                }
            }
            "subagent_start" -> {
                val agentId = payload.string("agentId") ?: return
                val display = payload.string("displayName") ?: payload.string("agentType") ?: "Subagent"
                val call = ToolCall(
                    id = "subagent-$agentId",
                    name = display,
                    toolType = ToolType.UNKNOWN,
                    command = "Subagent: ${payload.string("agentType") ?: display}",
                    status = "RUNNING"
                )
                update { message -> message.copy(toolCalls = message.toolCalls + call) }
            }
            "subagent_finish" -> {
                val agentId = payload.string("agentId") ?: return
                val status = payload.string("status") ?: "completed"
                update { message ->
                    message.copy(toolCalls = message.toolCalls.map { call ->
                        if (call.id != "subagent-$agentId") call
                        else call.copy(
                            status = if (status == "completed") "SUCCESS" else "FAILED",
                            output = payload.string("detail").orEmpty()
                        )
                    })
                }
            }
            "error" -> {
                val text = payload.string("message") ?: return
                update { it.copy(content = listOf(it.content, "⚠️ $text").filter { part -> part.isNotBlank() }.joinToString("\n\n")) }
            }
            "finish" -> Unit
            else -> Unit
        }
    }

    private fun describeInput(input: JsonObject): String =
        input.string("command")
            ?: input.string("path")
            ?: input.string("file_path")
            ?: input.string("prompt")
            ?: input.entries.take(3).joinToString(", ") { (key, value) ->
                "$key=${(value as? JsonPrimitive)?.content ?: "…"}"
            }

    private fun toolTypeOf(name: String): ToolType = when (name) {
        "run_terminal_command", "bash" -> ToolType.BASH
        "read_files", "read_subtree", "lookup_agent_info" -> ToolType.VIEW_FILE
        "write_file", "str_replace", "apply_patch", "propose_write_file", "propose_str_replace" -> ToolType.EDIT_FILE
        "list_directory" -> ToolType.LIST_DIR
        "code_search" -> ToolType.GREP_SEARCH
        "glob", "find_files" -> ToolType.FIND
        "web_search" -> ToolType.SEARCH_WEB
        "read_url", "read_docs" -> ToolType.READ_URL
        "ask_user" -> ToolType.ASK_CHOICE
        else -> ToolType.UNKNOWN
    }

    override fun stopStreaming() {
        val conversation = store.currentConversation.value ?: return
        val sessionId = conversation.sessionId
        turnJob?.cancel()
        turnJob = null
        _isStreaming.value = false
        _pendingApprovals.value = emptyList()
        store.messages.value = store.messages.value.map { if (it.isStreaming) it.copy(isStreaming = false) else it }
        backendScope.launch { client.cancel(sessionId) }
    }

    /** Sidebar: the stored transcript of a chat that is not open. */
    suspend fun loadMessages(id: String): List<ChatMessage> = chats.messages(id)

    fun renameConversation(id: String, title: String) {
        val conversation = _conversations.value.firstOrNull { it.id == id } ?: return
        val renamed = conversation.copy(title = title, updatedAt = System.currentTimeMillis())
        _conversations.value = _conversations.value.map { if (it.id == id) renamed else it }
        if (store.currentConversation.value?.id == id) store.currentConversation.value = renamed
        chats.save(renamed, chats.messages(id))
    }

    /** Freebuff has no archived list: the flag is kept with the chat and the sidebar filters on it. */
    fun setArchived(id: String, archived: Boolean) {
        val conversation = _conversations.value.firstOrNull { it.id == id } ?: return
        val changed = conversation.copy(archived = archived, updatedAt = System.currentTimeMillis())
        _conversations.value = _conversations.value.map { if (it.id == id) changed else it }
    }

    override fun deleteConversation(id: String) {
        chats.delete(id)
        _conversations.value = _conversations.value.filterNot { it.id == id }
        if (store.currentConversation.value?.id == id) {
            store.currentConversation.value = null
            store.messages.value = emptyList()
        }
        val sessionId = _conversations.value.firstOrNull { it.id == id }?.sessionId
        if (sessionId != null) backendScope.launch { client.deleteSession(sessionId) }
    }

    override fun forkConversation(id: String) {
        val source = _conversations.value.firstOrNull { it.id == id } ?: return
        val copy = source.copy(
            id = "freebuff-" + UUID.randomUUID(),
            title = source.title + " (copy)",
            sessionId = UUID.randomUUID().toString(),
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
        _conversations.value = listOf(copy) + _conversations.value
        chats.save(copy, chats.messages(id))
        selectConversation(copy.id)
    }

    override fun retryConnections() {
        backendScope.launch {
            refreshRuntime()
            if (prefs.connected.value) refreshModels()
        }
    }

    override fun onAppForegrounded() {
        backendScope.launch { if (_runtime.value?.running != true) refreshRuntime() }
    }

    /** The folder a fresh chat works in (shown by the agent sheet). */
    fun workspaceLabel(): String =
        prefs.workspace.value.ifBlank { "the project folder set in AntiGem" }
}
