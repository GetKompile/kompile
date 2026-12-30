package ai.kompile.chat.local.android.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import ai.kompile.chat.local.android.harness.HarnessOAuthSessionUi
import ai.kompile.chat.local.android.harness.HarnessProviderUi
import ai.kompile.chat.local.android.viewmodel.HarnessViewModel

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProvidersScreen(
    harnessVm: HarnessViewModel,
    onOpenChat: () -> Unit,
    onOpenLocalSettings: () -> Unit,
) {
    val providers by harnessVm.providers.collectAsState()
    val activeConfig by harnessVm.activeConfig.collectAsState()
    val models by harnessVm.discoveredModels.collectAsState()
    val modelsMessage by harnessVm.modelsMessage.collectAsState()
    val modelsErrors by harnessVm.modelsErrors.collectAsState()
    val modelsLoading by harnessVm.modelsLoading.collectAsState()
    val oauthSession by harnessVm.oauthSession.collectAsState()
    val statusBanner by harnessVm.statusBanner.collectAsState()
    val errorBanner by harnessVm.errorBanner.collectAsState()

    var apiKeyTarget by remember { mutableStateOf<HarnessProviderUi?>(null) }
    var routeTarget by remember { mutableStateOf<HarnessProviderUi?>(null) }

    LaunchedEffect(Unit) {
        harnessVm.refreshProvidersAndConfig()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Providers & Auth") },
                actions = {
                    IconButton(onClick = { harnessVm.refreshProvidersAndConfig() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh providers")
                    }
                },
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Active Chat Route",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(
                            text = if (activeConfig.isLocalRoute) {
                                "On-Device Local Model (SDX)"
                            } else {
                                "${activeConfig.provider}${if (activeConfig.model.isNotBlank()) " / ${activeConfig.model}" else ""}"
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (activeConfig.credentialName.isNotBlank()) {
                            Text(
                                text = "Account: ${activeConfig.credentialName}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onOpenChat) { Text("Open Chat") }
                            if (activeConfig.isLocalRoute) {
                                OutlinedButton(onClick = onOpenLocalSettings) { Text("Local Models") }
                            } else {
                                OutlinedButton(onClick = { harnessVm.selectRoute("kompile-local") }) {
                                    Text("Switch to Local SDX")
                                }
                            }
                        }
                    }
                }
            }

            if (!statusBanner.isNullOrBlank()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(statusBanner.orEmpty(), modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (!errorBanner.isNullOrBlank()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            errorBanner.orEmpty(),
                            modifier = Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            items(providers, key = { it.id }) { provider ->
                val isActive = activeConfig.provider.equals(provider.id, ignoreCase = true)
                ProviderCard(
                    provider = provider,
                    isActive = isActive,
                    onSelectLocal = {
                        harnessVm.selectRoute("kompile-local")
                        onOpenChat()
                    },
                    onConfigureRoute = {
                        routeTarget = provider
                        harnessVm.discoverModelsForProvider(provider.id)
                    },
                    onSaveApiKey = { apiKeyTarget = provider },
                    onStartOAuth = { method ->
                        harnessVm.startOAuthLogin(
                            providerId = provider.oauthProvider.ifBlank { provider.id },
                            method = method,
                            manual = method == "manual" || method == "setup-token",
                        )
                    },
                    onSwitchCredential = { name -> harnessVm.switchCredential(provider.id, name) },
                    onLogout = { name -> harnessVm.logoutProvider(provider.id, name) },
                )
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    apiKeyTarget?.let { target ->
        ApiKeyDialog(
            provider = target,
            onDismiss = { apiKeyTarget = null },
            onSave = { key, credName ->
                harnessVm.saveApiKey(target.id, key, credName)
                apiKeyTarget = null
            },
        )
    }

    routeTarget?.let { target ->
        SelectProviderModelDialog(
            provider = target,
            initialModel = if (activeConfig.provider.equals(target.id, ignoreCase = true)) activeConfig.model else "",
            initialBaseUrl = if (activeConfig.provider.equals(target.id, ignoreCase = true)) activeConfig.baseUrl else "",
            models = models,
            modelsMessage = modelsMessage,
            modelsErrors = modelsErrors,
            loading = modelsLoading,
            onRefreshModels = { url -> harnessVm.discoverModelsForProvider(target.id, url) },
            onDismiss = { routeTarget = null },
            onActivate = { modelId, baseUrl ->
                harnessVm.selectRoute(
                    provider = target.id,
                    model = modelId,
                    baseUrl = baseUrl,
                    credentialName = target.activeAccount,
                )
                routeTarget = null
                onOpenChat()
            },
        )
    }

    oauthSession?.let { session ->
        OAuthSessionDialog(
            session = session,
            onSubmitReply = harnessVm::submitOAuthReply,
            onCancel = harnessVm::dismissOAuthDialog,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderCard(
    provider: HarnessProviderUi,
    isActive: Boolean,
    onSelectLocal: () -> Unit,
    onConfigureRoute: () -> Unit,
    onSaveApiKey: () -> Unit,
    onStartOAuth: (method: String) -> Unit,
    onSwitchCredential: (String) -> Unit,
    onLogout: (String) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
        ),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = when {
                        provider.id == "kompile-local" -> Icons.Default.Memory
                        provider.connected -> Icons.Default.CheckCircle
                        else -> Icons.Default.Cloud
                    },
                    contentDescription = null,
                    tint = if (provider.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f)) {
                    Text(provider.label, style = MaterialTheme.typography.titleSmall)
                    Text(
                        provider.statusText.ifBlank { provider.id },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isActive) {
                    AssistChip(onClick = {}, label = { Text("Active") })
                }
            }

            if (provider.credentials.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    provider.credentials.forEach { cred ->
                        FilterChip(
                            selected = cred.active,
                            onClick = { onSwitchCredential(cred.name) },
                            label = { Text("${cred.name} (${cred.type})") },
                        )
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (provider.id == "kompile-local") {
                    Button(onClick = onSelectLocal) { Text("Use Local SDX") }
                } else {
                    if (provider.connected || provider.id == "kompile-peer") {
                        Button(onClick = onConfigureRoute) { Text("Select Model & Use") }
                    }
                    if (provider.supportsApiKey) {
                        OutlinedButton(onClick = onSaveApiKey) {
                            Icon(Icons.Default.Key, contentDescription = null)
                            Spacer(Modifier.padding(2.dp))
                            Text("API Key")
                        }
                    }
                    if (provider.interactiveLogin) {
                        val primaryMethod = provider.loginMethods.firstOrNull().orEmpty()
                        OutlinedButton(onClick = { onStartOAuth(primaryMethod) }) {
                            Icon(Icons.Default.LockOpen, contentDescription = null)
                            Spacer(Modifier.padding(2.dp))
                            Text(if (primaryMethod.isNotBlank()) "OAuth ($primaryMethod)" else "Sign in (OAuth)")
                        }
                    }
                    if (provider.connected && provider.id != "kompile-peer") {
                        TextButton(onClick = { onLogout(provider.activeAccount) }) {
                            Text("Sign out")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ApiKeyDialog(
    provider: HarnessProviderUi,
    onDismiss: () -> Unit,
    onSave: (apiKey: String, credentialName: String) -> Unit,
) {
    var apiKey by remember { mutableStateOf("") }
    var credName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("API Key for ${provider.label}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
                )
                OutlinedTextField(
                    value = credName,
                    onValueChange = { credName = it },
                    label = { Text("Account name (optional, e.g. personal or work)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(apiKey.trim(), credName.trim()) },
                enabled = apiKey.isNotBlank(),
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelectProviderModelDialog(
    provider: HarnessProviderUi,
    initialModel: String,
    initialBaseUrl: String,
    models: List<ai.kompile.chat.local.android.harness.HarnessModelUi>,
    modelsMessage: String?,
    modelsErrors: List<String>,
    loading: Boolean,
    onRefreshModels: (baseUrl: String) -> Unit,
    onDismiss: () -> Unit,
    onActivate: (modelId: String, baseUrl: String) -> Unit,
) {
    var modelId by remember { mutableStateOf(initialModel) }
    var baseUrl by remember { mutableStateOf(initialBaseUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Use ${provider.label}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = modelId,
                    onValueChange = { modelId = it },
                    label = {
                        Text(
                            if (provider.id == "kompile-peer") {
                                "Peer Model ID (<peer>/<model>)"
                            } else {
                                "Model ID (pick below or type any model)"
                            }
                        )
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
                )
                if (provider.id != "kompile-peer") {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Custom Base URL (optional)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onRefreshModels(baseUrl.trim()) }, enabled = !loading) {
                        Text(if (provider.id == "kompile-peer") "Refresh peer models" else "Discover live models")
                    }
                    if (loading) CircularProgressIndicator(modifier = Modifier.height(20.dp))
                }
                if (modelsErrors.isNotEmpty()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            modelsErrors.forEach { err ->
                                Text(
                                    err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                }
                if (models.isNotEmpty()) {
                    Text("Discovered models (${models.size}):", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        models.forEach { m ->
                            val chipLabel = if (provider.id == "kompile-peer" && m.peer.isNotBlank()) {
                                "${m.peer} / ${m.displayName}"
                            } else {
                                m.id
                            }
                            FilterChip(
                                selected = modelId == m.id,
                                onClick = { modelId = m.id },
                                label = { Text(chipLabel, maxLines = 1) },
                            )
                        }
                    }
                } else if (!loading) {
                    Text(
                        text = modelsMessage?.takeIf(String::isNotBlank)
                            ?: if (provider.id == "kompile-peer") {
                                "No peer models available. Start your desktop peer with `kompile peer listen --bind 0.0.0.0 --port 7337 --allow-models --only skills,memories,roles,transcripts --yes`."
                            } else {
                                "No models discovered yet. Tap Discover or type a model ID above."
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onActivate(modelId.trim(), baseUrl.trim()) },
                enabled = modelId.isNotBlank(),
            ) { Text(if (provider.id == "kompile-peer") "Use Peer Model" else "Activate") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun OAuthSessionDialog(
    session: HarnessOAuthSessionUi,
    onSubmitReply: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var replyText by remember(session.promptId) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Sign in: ${session.provider}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (session.statusMessage.isNotBlank()) {
                    Text(session.statusMessage, style = MaterialTheme.typography.bodySmall)
                }
                session.deviceUserCode?.let { code ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Device Code:", style = MaterialTheme.typography.labelMedium)
                            Text(code, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { clipboard.setText(AnnotatedString(code)) }) {
                                    Text("Copy Code")
                                }
                                session.deviceVerificationUri?.let { uri ->
                                    Button(onClick = {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
                                    }) { Text("Open Verification URL") }
                                }
                            }
                        }
                    }
                }
                session.authUrl?.let { url ->
                    if (!session.instructions.isNullOrBlank()) {
                        Text(session.instructions, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(
                        onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Open Sign-in in Browser") }
                }
                session.promptMessage?.let { prompt ->
                    Text(prompt, style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = replyText,
                        onValueChange = { replyText = it },
                        label = { Text("Paste redirect URL / code / token") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                    )
                    Button(
                        onClick = {
                            onSubmitReply(replyText.trim())
                            replyText = ""
                        },
                        enabled = replyText.isNotBlank(),
                    ) { Text("Submit") }
                }
                session.error?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onCancel) {
                Text(if (session.status == "running") "Cancel" else "Close")
            }
        },
    )
}
