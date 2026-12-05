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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.freebuff.FreebuffChatBackend
import kotlinx.coroutines.launch

/**
 * Settings → Freebuff: the account key, what the runtime on the server is doing, the account's model catalog and
 * the sign-out. The key is verified with Freebuff before it is kept (sealed in the Android Keystore, see
 * `FreebuffPreferences`); it is never shown again after that.
 */
@Composable
fun FreebuffSettingsScreen(backend: FreebuffChatBackend, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val connected by backend.prefs.connected.collectAsState()
    val email by backend.prefs.email.collectAsState()
    val runtime by backend.runtime.collectAsState()
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val refreshing by backend.isRefreshingModels.collectAsState()
    val error by backend.conversationError.collectAsState()

    var keyText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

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
                TextButton(onClick = { scope.launch { backend.refreshRuntime() } }) { Text("Check again") }
            }
        }

        // ---- the account -------------------------------------------------------------------------------------
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Account", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                if (connected) {
                    Text(email?.takeIf { it.isNotBlank() } ?: "Connected", fontSize = 13.sp)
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
                        "Paste a Freebuff API key (freebuff.com → Account → Developer API). It is checked with Freebuff, then kept sealed on this device.",
                        fontSize = 12.5.sp
                    )
                    OutlinedTextField(
                        value = keyText,
                        onValueChange = { keyText = it },
                        label = { Text("Freebuff API key") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = keyText.isNotBlank() && !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                val result = backend.connect(keyText.trim())
                                busy = false
                                message = result.fold(
                                    { who -> "Connected${if (who.isNullOrBlank()) "." else " as $who."}" },
                                    { it.message ?: "Freebuff did not accept that key." }
                                )
                                if (result.isSuccess) keyText = ""
                            }
                        }
                    ) { Text(if (busy) "Checking…" else "Connect") }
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
                        if (connected) "No models yet: reload them above." else "Connect an account to read its models.",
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

        Text(
            "Freebuff runs on the server's Node.js runtime: a chat sends one structured turn at a time, tool calls ask for approval in the chat, and Stop cancels the turn.",
            fontSize = 11.5.sp
        )
        Spacer(Modifier.height(4.dp))
    }
}
