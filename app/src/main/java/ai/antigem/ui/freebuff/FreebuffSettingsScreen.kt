package ai.antigem.ui.freebuff

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.freebuff.FreebuffChatBackend
import ai.antigem.data.agent.freebuff.FreebuffPreferences
import ai.antigem.data.agent.freebuff.FreebuffRuntime
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import android.content.Intent
import android.net.Uri

/**
 * Settings → Freebuff: sign in to Freebuff in the browser, what the runtime on the server is doing, the account's
 * model catalog and the sign-out.
 *
 * Signing in is Freebuff's own browser flow: the app asks the installed Freebuff CLI for a login URL, opens it in the
 * phone's browser, and the CLI keeps polling until the account approves it. The app never sees the password or the
 * session token; they live in the CLI's own credential store.
 */
@Composable
fun FreebuffSettingsScreen(backend: FreebuffChatBackend, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val connected by backend.prefs.connected.collectAsState()
    val email by backend.prefs.email.collectAsState()
    val cliVersion by backend.cliVersion.collectAsState()
    val runtime by backend.runtime.collectAsState()
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val refreshing by backend.isRefreshingModels.collectAsState()
    val error by backend.conversationError.collectAsState()
    val installState by backend.install.collectAsState()
    val effort by backend.prefs.effort.collectAsState()
    val context = LocalContext.current

    var signInUrl by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var mcpText by remember {
        mutableStateOf(
            runCatching { FreebuffRuntime.mcpFile(context).takeIf { it.isFile }?.readText().orEmpty() }
                .getOrDefault("")
        )
    }
    var mcpMessage by remember { mutableStateOf<String?>(null) }

    var selfTestSteps by remember { mutableStateOf<List<ai.antigem.data.agent.freebuff.FreebuffChatBackend.FreebuffSelfTestStep>>(emptyList()) }
    var selfTestLog by remember { mutableStateOf<String?>(null) }
    var selfTestBusy by remember { mutableStateOf(false) }
    var showDebug by remember { mutableStateOf(false) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current

    // While a browser sign-in is open, ask the CLI how it went.
    LaunchedEffect(signInUrl) {
        if (signInUrl == null) return@LaunchedEffect
        repeat(120) {
            delay(3_000)
            val state = backend.checkSignIn().getOrNull() ?: return@repeat
            if (state.signedIn) {
                message = "Signed in" + (state.email?.let { " as $it" } ?: "") + "."
                signInUrl = null
                return@LaunchedEffect
            }
            if (!state.running) {
                message = state.error ?: "The sign-in did not finish. Try again."
                signInUrl = null
                return@LaunchedEffect
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---- the runtime on the server ------------------------------------------------------------------------
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Runtime", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                val status = when {
                    runtime == null -> "Checking the server…"
                    runtime?.disabled == true -> "Turned off by the server (--no-freebuff)"
                    runtime?.running == true -> "Running on port ${runtime?.port}"
                    runtime?.starting == true -> "Starting…"
                    runtime?.available == false -> runtime?.error ?: "Not available on this server"
                    else -> runtime?.error ?: "Stopped"
                }
                Text(status, fontSize = 13.sp)
                runtime?.error?.takeIf { runtime?.running == true }?.let { Text(it, fontSize = 12.sp) }
                val installed = FreebuffRuntime.isInstalled(context)
                val cliInstalled = FreebuffRuntime.isCliInstalled(context)
                val node = FreebuffRuntime.nodeBinary(context).isFile
                Text(
                    (if (installed) "Runtime files: installed" else "Runtime files: not installed on this phone") +
                        " • " + (if (cliInstalled) "Freebuff CLI: installed" else "Freebuff CLI: not installed") +
                        " • " + (if (node) "Node.js: installed" else "Node.js: not installed"),
                    fontSize = 12.sp
                )
                cliVersion?.takeIf { it.isNotBlank() }?.let { Text("CLI version: $it", fontSize = 11.5.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        enabled = !installState.busy,
                        onClick = { scope.launch { backend.prepareRuntime(force = true) } }
                    ) { Text(if (installState.busy) "Installing…" else if (installed && cliInstalled && node) "Reinstall / update runtime" else "Install runtime") }
                    TextButton(onClick = { scope.launch { backend.refreshRuntime(); backend.refreshAccount() } }) { Text("Check again") }
                }
                installState.message?.let { Text(it, fontSize = 12.sp) }
            }
        }

        // ---- how much a turn may spend -----------------------------------------------------------------------
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Reasoning effort", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Sent with each turn as the engine's cost mode.", fontSize = 12.sp)
                val choices = listOf("" to "Default (the engine decides)") +
                    FreebuffPreferences.EFFORTS.map { value ->
                        value to (FreebuffPreferences.effortLabel(value) + " — " + when (value) {
                            "lite" -> "cheapest, fewest steps"
                            "normal" -> "balanced"
                            else -> "most thorough"
                        })
                    }
                choices.forEach { (value, label) ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            RadioButton(selected = effort == value, onClick = { backend.prefs.setEffort(value) })
                            Text(label, fontSize = 13.sp)
                        }
                    }
            }
        }

        // ---- the account -------------------------------------------------------------------------------------
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Account", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                if (connected) {
                    Text(email?.takeIf { it.isNotBlank() } ?: "Signed in", fontSize = 13.sp)
                    Text("The session is kept by the Freebuff CLI on this phone.", fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { scope.launch { backend.refreshModels() } }, enabled = !refreshing) {
                            Text(if (refreshing) "Loading models…" else "Reload models")
                        }
                        TextButton(onClick = {
                            backend.disconnect()
                            message = "Signed out."
                        }) { Text("Sign out") }
                    }
                } else {
                    Text(
                        "Sign in on Freebuff's own page. The browser opens freebuff.com, you approve the sign-in there, " +
                            "and the Freebuff CLI on this phone picks the session up. This app never sees your password.",
                        fontSize = 12.5.sp
                    )
                    Button(
                        enabled = !busy && !installState.busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                val result = backend.signIn()
                                busy = false
                                result.fold(
                                    { url ->
                                        signInUrl = url
                                        message = "Waiting for the sign-in to finish…"
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(
                                                    Intent.FLAG_ACTIVITY_NEW_TASK
                                                )
                                            )
                                        }
                                    },
                                    { it -> message = it.message ?: "Could not start the sign-in." }
                                )
                            }
                        }
                    ) { Text(if (busy) "Opening…" else "Sign in with Freebuff") }
                    signInUrl?.let { url ->
                        Text(url, fontSize = 11.sp)
                        TextButton(onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }) { Text("Open the sign-in page again") }
                    }
                }
                message?.let { Text(it, fontSize = 12.5.sp) }
                error?.let { Text(it, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error) }
            }
        }

        // ---- models ------------------------------------------------------------------------------------------
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Model", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                if (models.isEmpty()) {
                    Text(
                        if (connected) "No models yet: reload them above." else "Sign in to read the account's models.",
                        fontSize = 12.5.sp
                    )
                } else {
                    Text("Sent with each turn; the agent's own default when none is chosen.", fontSize = 12.sp)
                    models.forEach { model ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            RadioButton(selected = model.id == selected, onClick = { backend.selectModel(model.id) })
                            Column(Modifier.weight(1f)) {
                                Text(model.displayName, fontSize = 13.5.sp)
                                model.description?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 11.5.sp) }
                            }
                        }
                    }
                }
            }
        }

        // ---- skills and MCP ----------------------------------------------------------------------------------
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Skills and MCP", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                val skills = FreebuffRuntime.skillNames(context)
                Text(
                    "Skills: " + if (skills.isEmpty()) "none yet — put each one in " + FreebuffRuntime.skillsDir(context).absolutePath + "/<name>/SKILL.md"
                    else skills.joinToString(", "),
                    fontSize = 12.sp
                )
                Text(
                    "MCP servers (Claude Code format, {\"mcpServers\": {…}}), kept at " +
                        FreebuffRuntime.mcpFile(context).absolutePath + ":",
                    fontSize = 12.sp
                )
                OutlinedTextField(
                    value = mcpText,
                    onValueChange = { mcpText = it; mcpMessage = null },
                    label = { Text("mcp.json") },
                    placeholder = { Text("{\"mcpServers\": {}} — leave empty to remove") },
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        val raw = mcpText.trim()
                        val problem: String? = if (raw.isEmpty()) null else try {
                            JSONObject(raw)
                            null
                        } catch (e: Exception) {
                            "That is not valid JSON."
                        }
                        if (problem != null) {
                            mcpMessage = problem
                        } else {
                            scope.launch {
                                val saved = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val file = FreebuffRuntime.mcpFile(context)
                                        if (raw.isEmpty()) file.delete() else {
                                            file.parentFile?.mkdirs()
                                            file.writeText(raw)
                                        }
                                        true
                                    }.getOrElse { false }
                                }
                                mcpMessage = if (saved) "Saved. It is used from the next turn." else "Could not save the file."
                            }
                        }
                    }) { Text("Save MCP servers") }
                    TextButton(onClick = { scope.launch { backend.refreshSkills() } }) { Text("Reload skills") }
                }
                mcpMessage?.let { Text(it, fontSize = 12.sp) }
            }
        }

        // ---- self-test ----------------------------------------------------------------------------------------
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Self-test", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(
                    "Checks the runtime packages, Node.js, the workspace, the host, the sign-in, the model catalog, " +
                        "the CLI's own project-root probe and one tiny turn. Use it after installing or signing in.",
                    fontSize = 12.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { showDebug = true }
                    ) { Text("Open debug console") }
                    TextButton(
                        enabled = !selfTestBusy && !installState.busy,
                        onClick = {
                            selfTestBusy = true
                            scope.launch {
                                val (steps, log) = backend.runSelfTest()
                                selfTestSteps = steps
                                selfTestLog = log
                                selfTestBusy = false
                            }
                        }
                    ) { Text(if (selfTestBusy) "Running…" else "Run self-test") }
                    selfTestLog?.let { log ->
                        TextButton(onClick = {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(log))
                            message = "Copied the self-test log."
                        }) { Text("Copy log") }
                    }
                }
                selfTestSteps.forEach { step ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            if (step.ok) "✓" else "✗",
                            fontSize = 13.sp,
                            color = if (step.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(end = 6.dp)
                        )
                        Column(Modifier.weight(1f)) {
                            Text(step.name, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text(step.detail, fontSize = 11.5.sp)
                        }
                    }
                }
                selfTestLog?.let { log ->
                    Text(
                        log,
                        fontSize = 10.5.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                    )
                }
            }
        }

        Text(
            "A chat sends one structured turn at a time through the installed Freebuff CLI: Stop cancels the turn, and the " +
                "conversation continues from the CLI's own run state. The CLI runs its tools in the chosen workspace itself; " +
                "keep that workspace to a folder you are willing to let it change.",
            fontSize = 11.5.sp
        )
        Spacer(Modifier.height(4.dp))
    }

    if (showDebug) {
        FreebuffDebugDialog(backend = backend, onClose = { showDebug = false })
    }
}
