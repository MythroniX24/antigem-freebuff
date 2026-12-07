package ai.antigem.data.agent.freebuff

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Talks to the Freebuff runtime through the bridge's /api/freebuff/ routes.
 *
 * Everything is structured: JSON in, and Server-Sent Events out (`event:` +
 * `data:` frames). Nothing here reads terminal text.
 */
class FreebuffClient(private val bridge: AgyBridgeService = AgyBridgeService.instance) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false }
    private val jsonType = "application/json".toMediaType()

    /** A run streams for as long as the agent works; the read timeout must not cut it. */
    private val streamingClient by lazy {
        bridge.client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    }
    private val shortClient by lazy { bridge.client.newBuilder().readTimeout(60, TimeUnit.SECONDS).build() }

    private fun url(path: String) = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/freebuff" + path

    private fun post(path: String, body: JsonObject): Request = Request.Builder()
        .url(url(path))
        .post(json.encodeToString(JsonObject.serializer(), body).toRequestBody(jsonType))
        .build()

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        shortClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw FreebuffException(errorMessage(text) ?: "The server answered HTTP ${response.code}", response.code)
            }
            text
        }
    }

    private fun errorMessage(text: String): String? = runCatching {
        json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** The bridge's view of the runtime: installed, running, starting, or why not. */
    suspend fun status(): FreebuffStatus = withContext(Dispatchers.IO) {
        val text = execute(Request.Builder().url(url("/status")).get().build())
        val o = json.parseToJsonElement(text).jsonObject
        FreebuffStatus(
            available = o.bool("available"),
            running = o.bool("running"),
            starting = o.bool("starting"),
            disabled = o.bool("disabled"),
            port = o["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
            error = o["error"]?.jsonPrimitive?.content,
            logs = (o["logs"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNullSafe() } ?: emptyList()
        )
    }

    /** Starts the runtime (idempotent); false when the server cannot start it. */
    suspend fun start(): Boolean = runCatching {
        execute(post("/start", buildJsonObject { }))
        true
    }.getOrElse { false }

    /** Verifies a key against Freebuff and returns the account email when it reports one. */
    suspend fun verify(apiKey: String): String? {
        val text = execute(post("/v1/account/verify", buildJsonObject { put("apiKey", apiKey) }))
        return runCatching { json.parseToJsonElement(text).jsonObject["email"]?.jsonPrimitive?.contentOrNullSafe() }
            .getOrNull()
    }

    /** The account the installed Freebuff CLI is signed in to (browser sign-in). */
    suspend fun authStatus(): FreebuffAuth {
        val o = json.parseToJsonElement(execute(Request.Builder().url(url("/v1/auth/status")).get().build())).jsonObject
        val user = o["user"] as? JsonObject
        return FreebuffAuth(
            installed = o.bool("installed"),
            signedIn = o.bool("signedIn"),
            email = user?.string("email"),
            name = user?.string("name"),
            version = o.string("version"),
            error = o.string("error")
        )
    }

    /**
     * Starts the browser sign-in. The returned URL is Freebuff's own login page:
     * the account is signed in there, and the CLI picks the session up.
     */
    suspend fun startLogin(): String? {
        val text = execute(post("/v1/auth/login", buildJsonObject { }))
        return json.parseToJsonElement(text).jsonObject.string("url")
    }

    /** Whether the browser sign-in is still waiting, and who it signed in. */
    suspend fun loginState(): FreebuffLogin {
        val o = json.parseToJsonElement(execute(Request.Builder().url(url("/v1/auth/login/status")).get().build())).jsonObject
        val user = o["user"] as? JsonObject
        return FreebuffLogin(
            running = o.bool("running"),
            signedIn = o.bool("signedIn"),
            url = o.string("url"),
            email = user?.string("email"),
            name = user?.string("name"),
            error = o.string("error")
        )
    }

    /** Signs the CLI out (its stored credentials are deleted). */
    suspend fun logoutAccount() {
        execute(post("/v1/auth/logout", buildJsonObject { }))
    }

    /** The account's model catalog, read through the signed-in CLI at call time. */
    suspend fun catalog(): FreebuffCatalog {
        val text = execute(post("/v1/models", buildJsonObject { }))
        val root = json.parseToJsonElement(text).jsonObject
        val source = root["source"]?.jsonPrimitive?.contentOrNullSafe() ?: "catalog"
        val supportsSelection = root["supportsModelSelection"]?.jsonPrimitive?.content == "true"
        val rows = (root["models"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = o.string("id") ?: return@mapNotNull null
            FreebuffModel(
                key = id,
                handle = o.string("handle") ?: id,
                displayName = o.string("displayName") ?: id,
                tagline = o.string("tagline").orEmpty(),
                multimodal = o.bool("multimodal"),
                premium = o.bool("premium"),
                badges = (o["badges"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNullSafe() } ?: emptyList()
            )
        }
        return FreebuffCatalog(source = source, supportsSelection = supportsSelection, models = rows)
    }

    /**
     * Everything the debug console needs from the runtime in one round trip:
     * the host environment, the installed CLI's own probe and the recent
     * activity log. Each part fails on its own, so one broken route still
     * leaves the rest visible.
     */
    suspend fun debugReport(workspace: String): FreebuffDebugReport = withContext(Dispatchers.IO) {
        var error: String? = null

        val env = runCatching {
            json.parseToJsonElement(execute(Request.Builder().url(url("/v1/debug/env")).get().build())).jsonObject
        }.onFailure { error = "env: ${it.message}" }.getOrNull()

        val doctorUrl = url("/v1/debug/doctor") +
            if (workspace.isNotBlank()) "?cwd=" + enc(workspace) else ""
        val doctor = runCatching {
            json.parseToJsonElement(execute(Request.Builder().url(doctorUrl).get().build())).jsonObject
        }.onFailure { error = helperJoin(error, "doctor: ${it.message}") }.getOrNull()

        val log = runCatching {
            val text = execute(Request.Builder().url(url("/v1/debug/log?limit=400")).get().build())
            val entries = json.parseToJsonElement(text).jsonObject["entries"] as? kotlinx.serialization.json.JsonArray
            entries.orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                listOfNotNull(o.string("at"), o.string("tag"), o.string("message")).joinToString(" ")
            }
        }.onFailure { error = helperJoin(error, "log: ${it.message}") }.getOrDefault(emptyList())

        FreebuffDebugReport(env = env, doctor = doctor, hostLog = log, error = error)
    }

    private fun helperJoin(existing: String?, addition: String): String =
        listOfNotNull(existing, addition).joinToString("; ")

    /** Cancels the turn running in [sessionId]. */
    suspend fun cancel(sessionId: String): Boolean = runCatching {
        execute(post("/v1/runs/${enc(sessionId)}/cancel", buildJsonObject { }))
        true
    }.getOrElse { false }

    /** Answers an approval request the agent is waiting on. */
    suspend fun answerApproval(id: String, allow: Boolean) {
        runCatching {
            execute(post("/v1/approvals/${enc(id)}", buildJsonObject { put("decision", if (allow) "allow" else "deny") }))
        }
    }

    /** Forgets the runtime's stored run state for a deleted conversation. */
    suspend fun deleteSession(sessionId: String) {
        runCatching {
            withContext(Dispatchers.IO) {
                shortClient.newCall(
                    Request.Builder().url(url("/v1/sessions/${enc(sessionId)}")).delete().build()
                ).execute().close()
            }
        }
    }

    /**
     * Runs one turn and streams its structured events.
     *
     * The bridge authenticates the app and the host authenticates the bridge, so
     * the key travels only inside this request body.
     */
    fun run(
        sessionId: String,
        prompt: String,
        model: String?,
        workspace: String,
        effort: String? = null,
    ): Flow<FreebuffEvent> = callbackFlow {
        val body = buildJsonObject {
            put("sessionId", sessionId)
            put("prompt", prompt)
            if (!model.isNullOrBlank()) put("model", model)
            if (workspace.isNotBlank()) put("cwd", workspace)
            // lite | normal | max: the host turns this into the SDK's cost mode.
            if (!effort.isNullOrBlank()) put("effort", effort)
        }
        val request = Request.Builder()
            .url(url("/v1/runs"))
            .post(json.encodeToString(JsonObject.serializer(), body).toRequestBody(jsonType))
            .header("Accept", "text/event-stream")
            .build()
        val call = streamingClient.newCall(request)
        val thread = Thread {
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        val text = response.body?.string().orEmpty()
                        trySend(FreebuffEvent.Failed(errorMessage(text) ?: "The runtime answered HTTP ${response.code}", response.code))
                        return@use
                    }
                    val source = response.body?.source() ?: return@use
                    var event = "message"
                    val data = StringBuilder()
                    while (!source.exhausted()) {
                        val line = source.readUtf8LineStrict()
                        when {
                            line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                            line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                            line.isEmpty() -> {
                                if (data.isNotEmpty()) {
                                    trySend(parse(event, data.toString()))
                                    data.clear()
                                }
                                event = "message"
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                trySend(FreebuffEvent.Failed(e.message ?: "Could not reach the Freebuff runtime.", null))
            } finally {
                close()
            }
        }
        thread.isDaemon = true
        thread.start()
        awaitClose { call.cancel() }
    }

    private fun parse(event: String, data: String): FreebuffEvent {
        val payload = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull()
        return when (event) {
            "run_started" -> FreebuffEvent.Started(
                sessionId = payload?.string("sessionId").orEmpty(),
                model = payload?.string("model")
            )
            "agent_event" -> FreebuffEvent.Agent(payload ?: JsonObject(emptyMap()))
            "approval_request" -> FreebuffEvent.ApprovalRequested(
                id = payload?.string("id").orEmpty(),
                title = payload?.string("title") ?: "Approve this action",
                command = (payload?.get("detail") as? JsonObject)?.string("command").orEmpty(),
                cwd = (payload?.get("detail") as? JsonObject)?.string("cwd").orEmpty()
            )
            "approval_result" -> FreebuffEvent.ApprovalAnswered(
                decision = payload?.string("decision") ?: "deny"
            )
            "run_finished" -> FreebuffEvent.Finished(
                cancelled = payload?.bool("cancelled") == true,
                output = payload?.string("output")
            )
            "run_error" -> FreebuffEvent.Failed(
                payload?.string("message") ?: "The Freebuff runtime failed.",
                null
            )
            else -> FreebuffEvent.Ignored
        }
    }

    private fun enc(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
}

/** The bridge has no Freebuff support, or the runtime failed. */
class FreebuffException(message: String, val status: Int? = null) : Exception(message)

/** The account the installed Freebuff CLI is signed in to. */
data class FreebuffAuth(
    val installed: Boolean = false,
    val signedIn: Boolean = false,
    val email: String? = null,
    val name: String? = null,
    val version: String? = null,
    val error: String? = null
)

/** One browser sign-in attempt. */
data class FreebuffLogin(
    val running: Boolean = false,
    val signedIn: Boolean = false,
    val url: String? = null,
    val email: String? = null,
    val name: String? = null,
    val error: String? = null
)

/** The raw material of the debug console: host environment, CLI probe, host log. */
data class FreebuffDebugReport(
    val env: JsonObject? = null,
    val doctor: JsonObject? = null,
    val hostLog: List<String> = emptyList(),
    val error: String? = null
)

data class FreebuffStatus(
    val available: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val disabled: Boolean = false,
    val port: Int = 0,
    val error: String? = null,
    val logs: List<String> = emptyList()
)

data class FreebuffCatalog(
    val source: String = "catalog",
    val supportsSelection: Boolean = false,
    val models: List<FreebuffModel> = emptyList()
)

/** One catalog row: [key] is persisted, [handle] is sent when running. */
data class FreebuffModel(
    val key: String,
    val handle: String,
    val displayName: String,
    val tagline: String = "",
    val multimodal: Boolean = false,
    val premium: Boolean = false,
    val badges: List<String> = emptyList()
)

sealed class FreebuffEvent {
    data class Started(val sessionId: String, val model: String?) : FreebuffEvent()
    /** One PrintModeEvent from the Freebuff engine, verbatim. */
    data class Agent(val payload: JsonObject) : FreebuffEvent()
    data class ApprovalRequested(val id: String, val title: String, val command: String, val cwd: String) : FreebuffEvent()
    data class ApprovalAnswered(val decision: String) : FreebuffEvent()
    data class Finished(val cancelled: Boolean, val output: String?) : FreebuffEvent()
    data class Failed(val message: String, val status: Int?) : FreebuffEvent()
    data object Ignored : FreebuffEvent()
}

// ---- small JSON helpers shared by the Freebuff code

internal fun JsonObject.string(key: String): String? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNullSafe()

internal fun JsonObject.bool(key: String): Boolean = string(key) == "true"

internal fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? =
    if (this is kotlinx.serialization.json.JsonNull) null else content
