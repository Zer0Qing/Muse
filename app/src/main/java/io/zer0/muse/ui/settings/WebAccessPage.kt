package io.zer0.muse.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.surface.CardGroup
import io.zer0.muse.ui.common.surface.actionItem
import io.zer0.muse.ui.common.surface.switchItem
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.web.WebServer
import io.zer0.muse.web.WebServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.security.SecureRandom

/** 访问地址与 PIN 需要「一眼看到」的信息快照，组合成一屏之内的展示单元。 */
private data class WebAccessSnapshot(
    /** 服务真实运行状态（取自 WebServer，不看配置里的 enabled）。 */
    val running: Boolean,
    /** 实际监听端口；服务未运行时为配置端口。 */
    val port: Int,
    /** 最近一次启动失败原因。 */
    val lastError: String?,
    /** 当前可用访问地址。 */
    val address: WebAccessAddress,
    /** 当前 6 位 PIN；未生成时为空串。 */
    val pin: String,
)

@Composable
fun WebAccessPage(onBack: () -> Unit) {
    val settings: SettingsRepository = koinInject()
    val webServer: WebServer = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by settings.webServerConfigFlow.collectAsStateWithLifecycle(initialValue = WebServerConfig())
    val isRunning by webServer.isRunning.collectAsStateWithLifecycle(initialValue = false)
    val lastError by webServer.lastError.collectAsStateWithLifecycle(initialValue = null)
    // 端口以服务端实际监听为准：配置里的端口要等服务重启后才生效
    val port = webServer.status().port.takeIf { it > 0 } ?: config.port
    var lanIp by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(config.allowLan) {
        lanIp = withContext(Dispatchers.IO) { resolveLanIpAddress() }
    }
    val snapshot = WebAccessSnapshot(
        running = isRunning,
        port = port,
        lastError = lastError,
        address = resolveWebAccessAddress(config.allowLan, lanIp, port, config.httpsEnabled),
        pin = config.pin,
    )
    val host = remember(settings, webServer) { WebServerAccessHost(settings, webServer) }

    fun toggleEnabled(enabled: Boolean) {
        scope.launch {
            resultOf { applyWebAccessEnabled(host, config, enabled, isRunning) }
                .onSuccess { runningNow ->
                    if (enabled && !runningNow) {
                        MuseToast.show(context.getString(R.string.settings_web_status_failed, lastError.orEmpty()), 3500)
                    }
                }
                .onError { _, t -> MuseToast.show(context.getString(R.string.settings_web_failed, t?.message)) }
        }
    }

    fun toggleLan(allowLan: Boolean) {
        // 监听地址变化需要重启服务。
        scope.launch {
            resultOf { webServer.saveAndApplyConfig(config.copy(allowLan = allowLan)) }
                .onError { _, t -> MuseToast.show(context.getString(R.string.settings_web_failed, t?.message)) }
        }
    }

    fun regeneratePin() {
        val newPin = WebServerConfig.generateRandomPin(SecureRandom())
        scope.launch {
            resultOf { webServer.saveAndApplyConfig(config.copy(pin = newPin)) }
                .onSuccess {
                    MuseToast.show(context.getString(R.string.connection_service_pin_regenerated, newPin), 3500)
                }
                .onError { _, t -> MuseToast.show(context.getString(R.string.settings_web_failed, t?.message)) }
        }
    }

    SettingsSubPageScaffold(title = stringResource(R.string.connection_service_title), onBack = onBack) {
        item(key = "web_access_intro") {
            Text(
                text = stringResource(R.string.connection_service_intro),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
        }
        item(key = "web_access_hero") {
            WebAccessHeroCard(
                snapshot = snapshot,
                onCopyAddress = {
                    snapshot.address.url?.let { url ->
                        copyToClipboard(context, "Muse connection service", url)
                        MuseToast.show(context.getString(R.string.settings_web_address_copied, url))
                    }
                },
                onCopyPin = {
                    if (snapshot.pin.isNotBlank()) {
                        copyToClipboard(context, "Muse connection PIN", snapshot.pin)
                        MuseToast.show(context.getString(R.string.settings_web_pin_copied, snapshot.pin))
                    }
                },
            )
        }
        item(key = "web_access_switches") {
            WebAccessSwitchGroup(
                config = config,
                onToggleEnabled = ::toggleEnabled,
                onToggleLan = ::toggleLan,
                onRegeneratePin = ::regeneratePin,
            )
        }
    }
}

/** 连接服务的状态和凭据。 */
@Composable
private fun WebAccessHeroCard(snapshot: WebAccessSnapshot, onCopyAddress: () -> Unit, onCopyPin: () -> Unit) {
    val url = snapshot.address.url
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MuseShapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = when {
                    snapshot.running -> stringResource(R.string.settings_web_status_running, snapshot.port)
                    snapshot.lastError != null ->
                        stringResource(R.string.settings_web_status_failed, snapshot.lastError.orEmpty())
                    else -> stringResource(R.string.settings_web_not_running)
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (snapshot.running) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
            WebAccessValueRow(
                label = stringResource(R.string.settings_web_access_address),
                value = url ?: stringResource(R.string.settings_web_access_no_ip),
                faded = url == null,
                onCopy = onCopyAddress.takeIf { url != null },
                copyDescription = stringResource(R.string.settings_web_copy_address),
            )
            WebAccessValueRow(
                label = stringResource(R.string.connection_service_pin),
                value = snapshot.pin.ifBlank { stringResource(R.string.settings_web_pin_not_set) },
                faded = snapshot.pin.isBlank(),
                onCopy = onCopyPin.takeIf { snapshot.pin.isNotBlank() },
                copyDescription = stringResource(R.string.settings_web_copy_pin),
            )

        }
    }
}

/** 「标签 - 值 + 复制按钮」一行；值为空时用淡色提示文案而不是留白。 */
@Composable
private fun WebAccessValueRow(label: String, value: String, faded: Boolean, onCopy: (() -> Unit)?, copyDescription: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                fontWeight = FontWeight.SemiBold,
                color = if (faded) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (onCopy != null) {
                Spacer(modifier = Modifier.width(4.dp))
                MuseTactileButton(
                    icon = MuseIcons.copy,
                    onClick = onCopy,
                    contentDescription = copyDescription,
                    tint = MaterialTheme.colorScheme.onSurface,
                    iconSize = 20.dp,
                )
            }
        }
    }
}

/** 启用开关、局域网开关、PIN 重新生成三行。 */
@Composable
private fun WebAccessSwitchGroup(
    config: WebServerConfig,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleLan: (Boolean) -> Unit,
    onRegeneratePin: () -> Unit,
) {
    CardGroup {
        switchItem(
            key = "web_access_enabled",
            title = stringResource(R.string.connection_service_enable),
            checked = config.enabled,
            onCheckedChange = onToggleEnabled,
            leadingContent = {
                Icon(
                    imageVector = MuseIcons.router,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(MuseIconSizes.iconMedium),
                )
            },
        )
        switchItem(
            key = "web_access_lan",
            title = stringResource(R.string.settings_web_access_lan),
            subtitle = if (config.allowLan) {
                stringResource(R.string.connection_service_lan_on)
            } else {
                stringResource(R.string.settings_web_access_lan_off)
            },
            checked = config.allowLan,
            onCheckedChange = onToggleLan,
            leadingContent = {
                Icon(
                    imageVector = MuseIcons.wifi,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(MuseIconSizes.iconMedium),
                )
            },
        )
        actionItem(
            key = "web_access_regenerate_pin",
            title = stringResource(R.string.settings_web_regenerate_pin),
            onClick = onRegeneratePin,
        )
    }
}

/** 写入剪贴板；标签只用于系统剪贴板条目的可读描述。 */
private fun copyToClipboard(context: Context, label: String, value: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
}

/** 把 [SettingsRepository] 与 [WebServer] 适配成开关逻辑需要的副作用边界。 */
private class WebServerAccessHost(
    private val settings: SettingsRepository,
    private val webServer: WebServer,
) : WebAccessHost {
    override suspend fun saveConfig(config: WebServerConfig) {
        settings.saveWebServerConfig(config)
    }

    override suspend fun startServer(): Boolean = webServer.start()

    override suspend fun stopServer() {
        webServer.stop()
    }
}
