package io.zer0.muse.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.mcp.McpMarketDirectory
import io.zer0.muse.mcp.McpMarketDirectory.Auth
import io.zer0.muse.mcp.McpMarketNpmPackage
import io.zer0.muse.mcp.McpMarketUrlTemplate
import io.zer0.muse.mcp.McpRegistry
import io.zer0.muse.mcp.McpTransportType
import io.zer0.muse.runtime.MuseRuntime
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseDropdown
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.common.surface.CardGroup
import io.zer0.muse.ui.common.surface.navigationItem
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

@Composable
internal fun McpMarketPage(onBack: () -> Unit, onOpenServer: (String) -> Unit, onOpenRuntime: () -> Unit) {
    val registry: McpRegistry = koinInject()
    val installed by registry.servers.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var searched by rememberSaveable { mutableStateOf("") }
    var authSelection by rememberSaveable { mutableStateOf("") }
    var accessSelection by rememberSaveable { mutableStateOf("") }
    val accessFilter = McpMarketDirectory.Access.entries.firstOrNull { it.name == accessSelection }
    var runtimeSelection by rememberSaveable { mutableStateOf("") }
    var runtimeReady by remember { mutableStateOf(false) }
    val runtimeInstallState by io.zer0.muse.runtime.RuntimeInstallStatus.state.collectAsStateWithLifecycle()
    LaunchedEffect(runtimeInstallState) {
        runtimeReady = withContext(Dispatchers.IO) { io.zer0.muse.runtime.NodeLauncher.isAvailable(context) }
    }
    var transportSelection by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<McpMarketDirectory.Entry>>(emptyList()) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var completed by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<McpMarketDirectory.Entry?>(null) }
    var saving by remember { mutableStateOf(false) }
    val auth = Auth.entries.firstOrNull { it.name == authSelection }
    val transport = McpTransportType.entries.firstOrNull { it.name == transportSelection }
    val term = query.trim()
    val featured = McpMarketDirectory.featured.filter { entry ->
        entry.matches(auth, transport, accessFilter) && when (runtimeSelection) {
            "ready" -> entry.npmPackage == null || runtimeReady
            "node" -> entry.npmPackage != null
            "remote" -> entry.npmPackage == null
            else -> true
        } && (entry.title.contains(term, ignoreCase = true) ||
            entry.summaryRes?.let { context.getString(it).contains(term, ignoreCase = true) } == true)
    }
    val catalogEntries = entries.filter { entry ->
        entry.matches(auth, transport, accessFilter) && when (runtimeSelection) {
            "ready" -> entry.npmPackage == null || runtimeReady
            "node" -> entry.npmPackage != null
            "remote" -> entry.npmPackage == null
            else -> true
        } && McpMarketDirectory.featured.none { it.id == entry.id }
    }

    fun load(text: String, next: String?) {
        if (loading) return
        loading = true
        failed = false
        if (next == null) {
            entries = emptyList()
            cursor = null
            searched = text
        }
        scope.launch {
            try {
                val page = McpMarketDirectory.load(text, next)
                entries = (entries + page.entries).distinctBy(McpMarketDirectory.Entry::id)
                cursor = page.nextCursor?.takeUnless { it == next }
                completed = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logger.w("McpMarket", "MCP 目录加载失败", error)
                failed = true
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { load(searched, null) }
    SettingsSubPageScaffold(title = stringResource(R.string.mcp_market_title), onBack = onBack) {
        item(key = "search") {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                MuseTextField(
                    value = query,
                    onValueChange = { query = it.take(120) },
                    label = { Text(stringResource(R.string.mcp_market_search_label)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                MuseCapsuleButton(
                    text = stringResource(R.string.mcp_market_search),
                    loading = loading && cursor == null,
                    enabled = !loading,
                    onClick = { load(query.trim(), null) },
                )
            }
        }
        item(key = "filters") {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                val all = "" to stringResource(R.string.common_all)
                MuseDropdown(
                    value = authSelection,
                    onValueChange = { authSelection = it },
                    label = stringResource(R.string.mcp_market_auth_filter),
                    options = listOf(all) + Auth.entries.map { it.name to stringResource(it.label()) },
                )
                MuseDropdown(
                    value = accessSelection,
                    onValueChange = { accessSelection = it },
                    label = stringResource(R.string.mcp_market_access_filter),
                    options = listOf(all,
                        McpMarketDirectory.Access.LOCAL_CODE.name to stringResource(R.string.mcp_market_access_local),
                        McpMarketDirectory.Access.REMOTE_CONNECTION.name to stringResource(R.string.mcp_market_access_remote)),
                )
                MuseDropdown(
                    value = runtimeSelection,
                    onValueChange = { runtimeSelection = it },
                    label = stringResource(R.string.mcp_market_runtime_filter),
                    options = listOf(all,
                        "ready" to stringResource(R.string.mcp_market_runtime_ready),
                        "node" to stringResource(R.string.mcp_market_runtime_node),
                        "remote" to stringResource(R.string.mcp_market_runtime_remote)),
                )
                MuseDropdown(
                    value = transportSelection,
                    onValueChange = { transportSelection = it },
                    label = stringResource(R.string.settings_mcp_transport_type),
                    options = listOf(all) + McpTransportType.entries
                        .map { it.name to stringResource(it.label()) },
                )
            }
        }
        if (featured.isNotEmpty()) {
            item(key = "featured_title") {
                Text(stringResource(R.string.mcp_market_featured), style = MaterialTheme.typography.titleSmall)
            }
        }
        items(featured + catalogEntries, key = { it.id }) { entry ->
            val server = installed.firstOrNull(entry::ownsConnection)
            val subtitle = when {
                server != null -> stringResource(R.string.mcp_market_added)
                entry.summaryRes != null -> stringResource(entry.auth.label()) + " · " + stringResource(entry.summaryRes)
                else -> listOfNotNull(
                    entry.npmPackage?.let { stringResource(R.string.mcp_transport_stdio) },
                    stringResource(entry.auth.label()),
                    entry.description.ifBlank { entry.serverName },
                ).joinToString(" · ")
            }
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                if (entry.id == catalogEntries.firstOrNull()?.id) {
                    Text(stringResource(R.string.mcp_market_registry), style = MaterialTheme.typography.titleSmall)
                }
                CardGroup {
                    navigationItem(
                        key = entry.id,
                        title = entry.title,
                        subtitle = subtitle,
                        onClick = {
                            if (server != null && entry.addressTemplate == null) onOpenServer(server.id) else selected = entry
                        },
                    )
                }
            }
        }
        if (failed || (completed && !loading && featured.isEmpty() && catalogEntries.isEmpty())) {
            item(key = "notice") {
                Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                    Text(
                        text = stringResource(when {
                            failed -> R.string.mcp_market_load_failed
                            auth != null || transport != null -> R.string.mcp_market_filter_empty
                            else -> R.string.mcp_market_empty
                        }),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (failed) {
                        MuseCapsuleButton(
                            text = stringResource(R.string.common_retry),
                            onClick = { load(searched, cursor) },
                        )
                    }
                }
            }
        }
        cursor?.takeUnless { failed }?.let { next ->
            item(key = "more") {
                MuseCapsuleButton(
                    text = stringResource(R.string.mcp_market_next),
                    loading = loading,
                    onClick = { load(searched, next) },
                )
            }
        }
    }

    selected?.let { entry ->
        var token by remember(entry.id) { mutableStateOf("") }
        var headerValues by remember(entry.id) { mutableStateOf(entry.headers.associate { it.name to it.suggestedValue }) }
        val variables = entry.addressTemplate?.variables.orEmpty()
        val npm = entry.npmPackage
        var packageValues by remember(entry.id) { mutableStateOf(npm?.fields.orEmpty().associate { it.id to it.suggestedValue }) }
        val packageCommand = remember(npm, packageValues) { npm?.command(packageValues) }
        val packageValid = npm == null || packageCommand != null && npm.environment(packageValues) != null
        val nodeReady by produceState<Boolean?>(null, npm, context) {
            value = null
            value = if (npm == null) null else withContext(Dispatchers.IO) { MuseRuntime.isReady(context) }
        }
        var addressValues by remember(entry.id) { mutableStateOf(variables.associate { it.name to it.suggestedValue }) }
        val address = remember(entry, addressValues) { entry.resolvedUrl(addressValues) }
        val existing = address?.let { resolved -> installed.firstOrNull { it.url == resolved && entry.ownsConnection(it) } }
        val bearer = token.trim()
        val needsToken = entry.auth == Auth.TOKEN
        val tokenValid = !needsToken || (bearer.length in 1..4096 && bearer.all { it in '!'..'~' })
        val headersValid = entry.headers.all { it.accepts(headerValues[it.name].orEmpty()) }
        val addDisabled = npm != null || !entry.auth.connectOnAdd
        MuseDialog(
            onDismissRequest = { if (!saving) selected = null },
            title = entry.title,
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                    if (addDisabled) {
                        val identity = listOf(entry.serverName, entry.version.takeIf { npm == null })
                        Text(identity.filterNotNull().filter(String::isNotBlank).joinToString(" · "))
                    }
                    Text(stringResource(entry.transport.label()), style = MaterialTheme.typography.labelMedium)
                    if (npm != null) {
                        McpMarketNpmDetails(npm, packageCommand, packageValid, packageValues, nodeReady, saving, onOpenRuntime) { name, value ->
                            packageValues = packageValues + (name to value)
                        }
                    } else if (variables.isEmpty()) {
                        Text(entry.url)
                    } else {
                        McpMarketAddressFields(variables, addressValues, saving) { name, value ->
                            addressValues = addressValues + (name to value)
                        }
                        Text(stringResource(R.string.mcp_address), style = MaterialTheme.typography.labelMedium)
                        Text(address ?: entry.url)
                        if (address == null && variables.all { it.accepts(addressValues[it.name].orEmpty()) }) {
                            Text(stringResource(R.string.mcp_market_address_invalid), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (existing == null && npm == null) {
                        Text(stringResource(entry.auth.hint()), style = MaterialTheme.typography.bodyMedium)
                    }
                    if (needsToken && existing == null) {
                        MuseTextField(
                            value = token,
                            onValueChange = { token = it },
                            label = { Text(stringResource(R.string.mcp_market_token_label)) },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !saving,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation(),
                        )
                    }
                    for (header in if (existing == null) entry.headers else emptyList()) {
                        val label = if (header.required) stringResource(R.string.mcp_market_required_field, header.name) else header.name
                        val value = headerValues[header.name].orEmpty()
                        if (header.choices.isNotEmpty()) {
                            val choices = header.choices.map { it to it }
                            MuseDropdown(
                                value = value,
                                onValueChange = { if (!saving) headerValues = headerValues + (header.name to it) },
                                label = label,
                                options = if (header.required) choices else listOf("" to stringResource(R.string.mcp_market_skip_field)) + choices,
                            )
                            if (header.description.isNotBlank()) Text(header.description, style = MaterialTheme.typography.bodySmall)
                        } else {
                            MuseTextField(
                                value = value,
                                onValueChange = { headerValues = headerValues + (header.name to it.take(4096)) },
                                label = { Text(label) },
                                supportingText = {
                                    when {
                                        value.isNotEmpty() && !header.accepts(value) ->
                                            Text(stringResource(R.string.mcp_market_header_invalid))
                                        header.description.isNotBlank() -> Text(header.description)
                                    }
                                },
                                enabled = !saving,
                                singleLine = true,
                                isError = value.isNotEmpty() && !header.accepts(value),
                                keyboardOptions = if (header.secret) KeyboardOptions(keyboardType = KeyboardType.Password)
                                else KeyboardOptions.Default,
                                visualTransformation = if (header.secret) PasswordVisualTransformation() else VisualTransformation.None,
                            )
                        }
                    }
                }
            },
            confirmText = stringResource(when {
                existing != null -> R.string.mcp_market_open_connection
                addDisabled -> R.string.mcp_market_add
                else -> R.string.mcp_save_connect
            }),
            confirmEnabled = !saving && address != null && (existing != null || tokenValid && headersValid && packageValid),
            onConfirm = {
                if (existing != null) {
                    selected = null
                    onOpenServer(existing.id)
                    return@MuseDialog
                }
                val submittedHeaders = headerValues
                val submittedAddressValues = addressValues
                val submittedPackageValues = packageValues
                saving = true
                scope.launch {
                    try {
                        val config = entry.toConfig(bearer, submittedHeaders, submittedAddressValues, submittedPackageValues)
                        if (registry.addServer(config)) {
                            selected = null
                            onOpenServer(config.id)
                        } else {
                            MuseToast.show(context.getString(R.string.mcp_market_add_failed))
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Logger.w("McpMarket", "MCP 配置未能保存", error)
                        MuseToast.show(context.getString(R.string.mcp_market_add_failed))
                    } finally {
                        saving = false
                    }
                }
            },
        )
    }
}

@Composable
private fun McpMarketNpmDetails(
    npm: McpMarketNpmPackage,
    command: String?,
    packageValid: Boolean,
    values: Map<String, String>,
    nodeReady: Boolean?,
    saving: Boolean,
    onOpenRuntime: () -> Unit,
    onChange: (String, String) -> Unit,
) {
    Text(npm.spec, style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.mcp_market_npm_run_hint), style = MaterialTheme.typography.bodyMedium)
    if (nodeReady == false) {
        Text(stringResource(R.string.mcp_issue_runtime), style = MaterialTheme.typography.bodySmall)
        MuseCapsuleButton(text = stringResource(R.string.mcp_install_runtime), enabled = !saving, onClick = onOpenRuntime)
    }
    for (field in npm.fields) {
        val label = if (field.required) stringResource(R.string.mcp_market_required_field, field.label) else field.label
        val value = values[field.id].orEmpty()
        if (field.choices.isNotEmpty() && !field.repeated) {
            val options = field.choices.map { it to it }
            MuseDropdown(
                value = value,
                onValueChange = { if (!saving) onChange(field.id, it) },
                label = label,
                options = if (field.required) options else listOf("" to stringResource(R.string.mcp_market_skip_field)) + options,
            )
            if (field.description.isNotBlank()) Text(field.description, style = MaterialTheme.typography.bodySmall)
        } else {
            val invalid = value.isNotBlank() && field.values(value) == null
            MuseTextField(
                value = value,
                onValueChange = { if (it.length <= field.maxInputLength) onChange(field.id, it) },
                label = { Text(label) },
                supportingText = {
                    when {
                        invalid -> Text(stringResource(R.string.mcp_market_npm_input_invalid))
                        else -> Column {
                            if (field.description.isNotBlank()) Text(field.description)
                            if (field.repeated) Text(stringResource(R.string.mcp_market_npm_repeated))
                        }
                    }
                },
                enabled = !saving,
                singleLine = !field.repeated,
                isError = invalid,
                keyboardOptions = if (field.secret) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
                visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
            )
        }
    }
    if (command != null) {
        Text(stringResource(R.string.settings_mcp_stdio_command), style = MaterialTheme.typography.labelMedium)
        Text(command, style = MaterialTheme.typography.bodySmall)
    }
    if (!packageValid && npm.fields.all { it.values(values[it.id].orEmpty()) != null }) {
        Text(stringResource(R.string.mcp_market_npm_combination_invalid), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun McpMarketAddressFields(
    variables: List<McpMarketUrlTemplate.Variable>,
    values: Map<String, String>,
    saving: Boolean,
    onChange: (String, String) -> Unit,
) {
    for (variable in variables) {
        val label = if (variable.required) stringResource(R.string.mcp_market_required_field, variable.name) else variable.name
        val value = values[variable.name].orEmpty()
        if (variable.choices.isNotEmpty()) {
            val options = variable.choices.map { it to it }
            MuseDropdown(
                value = value,
                onValueChange = { if (!saving) onChange(variable.name, it) },
                label = label,
                options = if (variable.required) options else listOf("" to stringResource(R.string.mcp_market_skip_field)) + options,
            )
            if (variable.description.isNotBlank()) Text(variable.description, style = MaterialTheme.typography.bodySmall)
        } else {
            val invalid = value.isNotEmpty() && !variable.accepts(value)
            MuseTextField(
                value = value,
                onValueChange = { onChange(variable.name, it.take(McpMarketUrlTemplate.MAX_VALUE_LENGTH)) },
                label = { Text(label) },
                supportingText = {
                    when {
                        invalid && variable.hostLabel -> Text(stringResource(R.string.mcp_market_host_label_invalid))
                        invalid -> Text(stringResource(R.string.mcp_market_address_invalid))
                        variable.description.isNotBlank() -> Text(variable.description)
                    }
                },
                enabled = !saving,
                isError = invalid,
                singleLine = true,
            )
        }
    }
}

private fun Auth.label(): Int = when (this) {
    Auth.REGISTRY -> R.string.mcp_market_auth_unlisted
    Auth.NONE -> R.string.mcp_market_auth_none
    Auth.TOKEN -> R.string.mcp_market_auth_token
    Auth.OAUTH -> R.string.mcp_market_auth_oauth
    Auth.HEADERS -> R.string.mcp_market_auth_headers
    Auth.ENVIRONMENT -> R.string.mcp_market_auth_environment
}

private fun Auth.hint(): Int = when (this) {
    Auth.REGISTRY, Auth.HEADERS, Auth.ENVIRONMENT -> R.string.mcp_market_add_hint
    Auth.NONE -> R.string.mcp_market_connect_no_auth
    Auth.TOKEN -> R.string.mcp_market_connect_token
    Auth.OAUTH -> R.string.mcp_market_connect_oauth
}
