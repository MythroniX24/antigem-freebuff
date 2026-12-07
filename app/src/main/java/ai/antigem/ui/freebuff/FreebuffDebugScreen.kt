package ai.antigem.ui.freebuff

import ai.antigem.BuildConfig
import ai.antigem.data.agent.freebuff.FreebuffChatBackend
import ai.antigem.data.agent.freebuff.FreebuffDebugReport
import ai.antigem.data.agent.freebuff.FreebuffPreferences
import ai.antigem.data.agent.freebuff.FreebuffRuntime
import ai.antigem.data.agent.freebuff.string
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings → Freebuff → Debug console.
 *
 * One screen that answers "why did the turn fail" on the phone itself: the
 * installed packages and their stamps, Node and the CLI versions, the CLI's own
 * `doctor` probe (which project root it selected and whether its engine sees
 * it), the host's environment and activity log, and a live log of this app's
 * Freebuff calls and events. Every line can be copied into a bug report.
 */
@Composable
fun FreebuffDebugDialog(backend: FreebuffChatBackend, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    val lines by backend.debugLines.collectAsState()
    val runtime by backend.runtime.collectAsState()
    val cliVersion by backend.cliVersion.collectAsState()
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val connected by backend.prefs.connected.collectAsState()
    val email by backend.prefs.email.collectAsState()
    val effort by backend.prefs.effort.collectAsState()

    var report by remember { mutableStateOf<FreebuffDebugReport?>(null) }
    var steps by remember { mutableStateOf<List<FreebuffChatBackend.FreebuffSelfTestStep>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var nodeVersion by remember { mutableStateOf<String?>(null) }

    val stamp = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    fun clock(at: Long): String = stamp.format(Date(at))

    suspend fun refresh() {
        report = runCatching { backend.debugReport() }.getOrNull()
        nodeVersion = FreebuffRuntime.nodeVersion(context)
    }

    androidx.compose.runtime.LaunchedEffect(Unit) { refresh() }

    fun fullText(): String = buildString {
        appendLine("AntiGem ${BuildConfig.VERSION_NAME} — Freebuff debug console")
        appendLine("generated ${Date()}")
        appendLine()
        appendLine("== Environment ==")
        environmentRows(
            context = context,
            backend = backend,
            runtime = runtime,
            cliVersion = cliVersion,
            connected = connected,
            email = email,
            models = models.size,
            selected = selected,
            effort = effort,
            nodeVersion = nodeVersion,
        ).forEach { (name, value) -> appendLine("$name: $value") }
        appendLine()
        appendLine("== Checks ==")
        steps.forEach { step ->
            appendLine("${if (step.ok) "PASS" else "FAIL"} ${step.name}: ${step.detail}")
        }
        appendLine()
        appendLine("== CLI doctor ==")
        appendLine(report?.doctor?.toString() ?: "(no answer)")
        appendLine()
        appendLine("== Host environment ==")
        appendLine(report?.env?.toString() ?: "(no answer)")
        report?.error?.let { appendLine("probe error: $it") }
        appendLine()
        appendLine("== App activity ==")
        lines.forEach { appendLine("${clock(it.at)} [${it.tag}] ${it.message}") }
        appendLine()
        appendLine("== Host log ==")
        report?.hostLog?.forEach { appendLine(it) }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, top = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Freebuff debug console", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "Everything this app knows about the runtime, in one place.",
                            fontSize = 11.5.sp
                        )
                    }
                    TextButton(onClick = onClose) { Text("Close") }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                val (result, _) = backend.runSelfTest()
                                steps = result
                                refresh()
                                busy = false
                            }
                        }
                    ) { Text(if (busy) "Checking…" else "Run all checks") }
                    TextButton(enabled = !busy, onClick = { scope.launch { refresh() } }) { Text("Refresh") }
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(fullText()))
                    }) { Text("Copy all") }
                    TextButton(onClick = { backend.clearDebug() }) { Text("Clear log") }
                }

                HorizontalDivider()

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item {
                        DebugCard("Environment") {
                            environmentRows(
                                context = context,
                                backend = backend,
                                runtime = runtime,
                                cliVersion = cliVersion,
                                connected = connected,
                                email = email,
                                models = models.size,
                                selected = selected,
                                effort = effort,
                                nodeVersion = nodeVersion,
                            ).forEach { (name, value) -> DebugRow(name, value) }
                        }
                    }

                    if (steps.isNotEmpty()) {
                        item {
                            DebugCard("Checks") {
                                steps.forEach { step ->
                                    Row(Modifier.fillMaxWidth()) {
                                        Text(
                                            if (step.ok) "✓" else "✗",
                                            fontSize = 12.sp,
                                            color = if (step.ok) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.error,
                                            modifier = Modifier.padding(end = 6.dp)
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(step.name, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                                            Text(step.detail, fontSize = 11.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item {
                        DebugCard("CLI doctor (project root, session, catalog)") {
                            val doctor = report?.doctor
                            val session = doctor?.get("session") as? JsonObject
                            val catalog = doctor?.get("catalog") as? JsonObject
                            if (doctor == null) {
                                Text(
                                    report?.error ?: "The runtime did not answer the probe.",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.error
                                )
                            } else {
                                DebugRow("CLI version", doctor.string("version") ?: "—")
                                DebugRow("Node", doctor.string("node") ?: "—")
                                DebugRow("Platform", doctor.string("platform") ?: "—")
                                DebugRow("Project root", doctor.string("projectRoot") ?: "(none selected)")
                                DebugRow(
                                    "Root shared with engine",
                                    if (doctor.string("projectRootShared") == "true") "yes" else "NO — this is the bug"
                                )
                                DebugRow(
                                    "Engine reads the root",
                                    when (doctor.string("engineSeesRoot")) {
                                        "true" -> "yes"
                                        "false" -> "NO — this is the bug"
                                        else -> "not reported by this CLI"
                                    }
                                )
                                doctor.string("projectRootError")?.let { DebugRow("Root error", it) }
                                doctor.string("engineError")?.let { DebugRow("Engine error", it) }
                                DebugRow("Workspace probed", doctor.string("workspace") ?: "—")
                                DebugRow("Credentials dir", doctor.string("configDir") ?: "—")
                                DebugRow("Signed in", doctor.string("signedIn") ?: "—")
                                DebugRow(
                                    "Catalog",
                                    catalog?.let { c ->
                                        if (c.string("error") != null) "error: " + c.string("error")
                                        else (c.string("models") ?: "0") + " models, recommended " +
                                            (c.string("recommended") ?: "—")
                                    } ?: "—"
                                )
                                DebugRow(
                                    "Account's live session",
                                    session?.let { s ->
                                        if (s.string("error") != null) "error: " + s.string("error")
                                        else (s.string("status") ?: "—") + " on " + (s.string("model") ?: "—") +
                                            (s.string("instanceId")?.take(8)?.let { " ($it)" } ?: "")
                                    } ?: "—"
                                )
                                Text(
                                    doctor.toString(),
                                    fontSize = 9.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }
                    }

                    item {
                        DebugCard("Host environment") {
                            val env = report?.env
                            if (env == null) {
                                Text("No answer from the runtime host.", fontSize = 11.5.sp)
                            } else {
                                env.entries.forEach { (key, value) ->
                                    DebugRow(key, value.toString().removeSurrounding("\""))
                                }
                            }
                        }
                    }

                    item { Text("App activity (live)", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    if (lines.isEmpty()) {
                        item { Text("Nothing recorded yet.", fontSize = 11.5.sp) }
                    }
                    items(lines) { line ->
                        Text(
                            "${clock(line.at)} [${line.tag}] ${line.message}",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    item { Text("Host log (CLI spawns, stderr, refusals)", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    val hostLog = report?.hostLog.orEmpty()
                    if (hostLog.isEmpty()) {
                        item { Text("No answer from the runtime host log.", fontSize = 11.5.sp) }
                    }
                    items(hostLog) { line ->
                        Text(line, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@Composable
private fun DebugCard(title: String, content: @Composable () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun DebugRow(name: String, value: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(name, fontSize = 10.5.sp)
        Text(value, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
    }
}

/** The environment rows, shared by the screen and the copied report. */
private fun environmentRows(
    context: android.content.Context,
    backend: FreebuffChatBackend,
    runtime: ai.antigem.data.agent.freebuff.FreebuffStatus?,
    cliVersion: String?,
    connected: Boolean,
    email: String?,
    models: Int,
    selected: String,
    effort: String,
    nodeVersion: String?,
): List<Pair<String, String>> {
    val workspace = backend.prefs.workspace.value
    return listOf(
        "App version" to BuildConfig.VERSION_NAME,
        "Runtime status" to when {
            runtime == null -> "not checked"
            runtime.disabled -> "turned off on the server"
            runtime.running -> "running on port ${runtime.port}"
            runtime.starting -> "starting"
            else -> runtime.error ?: "stopped"
        },
        "Host installed" to FreebuffRuntime.hostDir(context).absolutePath,
        "CLI installed" to FreebuffRuntime.cliDir(context).absolutePath,
        "Packages up to date" to if (FreebuffRuntime.isUpToDate(context)) "yes" else "NO — reinstall the runtime",
        "Package stamps" to FreebuffRuntime.stamps(context),
        "CLI version" to (cliVersion ?: "—"),
        "Node binary" to FreebuffRuntime.nodeBinary(context).absolutePath,
        "Node version" to (nodeVersion ?: "—"),
        "Account" to if (connected) (email?.takeIf { it.isNotBlank() } ?: "signed in") else "not signed in",
        "Models loaded" to models.toString(),
        "Selected model" to selected.ifBlank { "(agent default)" },
        "Effort" to FreebuffPreferences.effortLabel(effort),
        "Workspace" to workspace.ifBlank { "(the runtime's own project folder)" },
        "MCP file" to FreebuffRuntime.mcpFile(context).absolutePath,
        "Skills dir" to FreebuffRuntime.skillsDir(context).absolutePath,
    )
}
