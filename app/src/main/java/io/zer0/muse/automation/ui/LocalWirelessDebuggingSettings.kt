package io.zer0.muse.automation.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.automation.AutomationInitializer
import io.zer0.muse.automation.localadb.LocalWirelessDebugging
import io.zer0.muse.automation.localadb.LocalWirelessDebugging.SetupResult
import io.zer0.muse.automation.localadb.LocalWirelessDebugging.WirelessSetting
import io.zer0.muse.ui.common.form.IosCapsuleButtonVariant
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class LocalAdbSetupStep { START, PAIR, CONNECT }

@Composable
internal fun LocalWirelessDebuggingSettings() {
    val debugging = AutomationInitializer.localWirelessDebugging
    if (debugging == null) {
        Text(stringResource(R.string.local_adb_unavailable), modifier = Modifier.padding(MuseSpacing.md))
        return
    }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val status by debugging.status.collectAsStateWithLifecycle()
    val wirelessSetting by debugging.wirelessSetting.collectAsStateWithLifecycle()
    val connected = status == LocalWirelessDebugging.Status.CONNECTED
    var step by rememberSaveable { mutableStateOf(LocalAdbSetupStep.START) }
    var busy by remember { mutableStateOf(false) }
    var port by rememberSaveable { mutableStateOf("") }
    var pairPort by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<Int?>(null) }

    fun submit(action: suspend () -> Int?) {
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                notice = action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logger.w("LocalWirelessDebug", "Setup action failed (${error.javaClass.simpleName})")
                notice = R.string.local_adb_setup_failed
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(connected) {
        if (connected) step = LocalAdbSetupStep.CONNECT
    }

    DisposableEffect(lifecycleOwner, debugging) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) scope.launch { debugging.refresh() }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = MuseSpacing.md, vertical = MuseSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm),
    ) {
        Text(
            stringResource(if (connected) R.string.local_adb_connected else R.string.local_adb_disconnected),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            stringResource(if (connected) R.string.local_adb_assistant_help else R.string.local_adb_scope),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (connected) {
            MuseCapsuleButton(
                text = stringResource(R.string.local_adb_check_connection),
                enabled = !busy,
                onClick = {
                    submit {
                        val result = debugging.checkConnection()
                        if (result == SetupResult.CONNECTED) R.string.local_adb_check_success else result.messageRes()
                    }
                },
            )
            MuseCapsuleButton(
                text = stringResource(R.string.local_adb_disconnect),
                enabled = !busy,
                variant = IosCapsuleButtonVariant.Text,
                onClick = { submit { debugging.disconnect(); null } },
            )
        } else {
            val settingLabel = when (wirelessSetting) {
                WirelessSetting.ON -> R.string.local_adb_switch_on
                WirelessSetting.OFF -> R.string.local_adb_switch_off
                WirelessSetting.UNKNOWN -> R.string.local_adb_switch_unknown
            }
            if (notice != settingLabel) {
                Text(stringResource(settingLabel), style = MaterialTheme.typography.bodySmall)
            }
            MuseCapsuleButton(
                text = stringResource(R.string.local_adb_open_settings),
                enabled = !busy,
                variant = IosCapsuleButtonVariant.Text,
                onClick = {
                    try {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    } catch (e: android.content.ActivityNotFoundException) {
                        Logger.w("LocalWirelessDebug", "Developer options cannot be launched", e)
                        notice = R.string.local_adb_settings_unavailable
                    } catch (e: SecurityException) {
                        Logger.w("LocalWirelessDebug", "Developer options cannot be opened", e)
                        notice = R.string.local_adb_settings_unavailable
                    }
                },
            )
            when (step) {
                LocalAdbSetupStep.START -> {
                    MuseCapsuleButton(
                        text = stringResource(R.string.local_adb_start_pair),
                        enabled = !busy,
                        onClick = {
                            notice = null
                            step = LocalAdbSetupStep.PAIR
                        },
                    )
                    MuseCapsuleButton(
                        text = stringResource(R.string.local_adb_skip_pair),
                        enabled = !busy,
                        variant = IosCapsuleButtonVariant.Text,
                        onClick = {
                            notice = null
                            step = LocalAdbSetupStep.CONNECT
                        },
                    )
                }
                LocalAdbSetupStep.PAIR -> {
                    Text(stringResource(R.string.local_adb_pair_help), style = MaterialTheme.typography.bodyMedium)
                    LocalAdbDigits(pairPort, { pairPort = it }, R.string.local_adb_pair_port, !busy)
                    LocalAdbDigits(code, { code = it }, R.string.local_adb_pair_code, !busy, secret = true)
                    MuseCapsuleButton(
                        text = stringResource(R.string.local_adb_pair),
                        enabled = !busy && wirelessSetting != WirelessSetting.OFF &&
                            LocalWirelessDebugging.validPort(pairPort.toIntOrNull()) && code.length == 6,
                        onClick = {
                            val enteredCode = code
                            val enteredPort = pairPort.toIntOrNull()
                            code = ""
                            submit {
                                val result = debugging.pair(enteredPort, enteredCode)
                                if (result == SetupResult.PAIRED) {
                                    pairPort = ""
                                    step = LocalAdbSetupStep.CONNECT
                                }
                                result.messageRes()
                            }
                        },
                    )
                    MuseCapsuleButton(
                        text = stringResource(R.string.common_cancel),
                        enabled = !busy,
                        variant = IosCapsuleButtonVariant.Text,
                        onClick = {
                            code = ""
                            pairPort = ""
                            notice = null
                            step = LocalAdbSetupStep.START
                        },
                    )
                }
                LocalAdbSetupStep.CONNECT -> {
                    Text(stringResource(R.string.local_adb_connect_help), style = MaterialTheme.typography.bodyMedium)
                    LocalAdbDigits(port, { port = it }, R.string.local_adb_connect_port, !busy)
                    MuseCapsuleButton(
                        text = stringResource(R.string.local_adb_find_port),
                        enabled = !busy && wirelessSetting != WirelessSetting.OFF,
                        onClick = { submit {
                            when (val result = io.zer0.muse.automation.localadb.LocalAdbDiscovery.find(context)) {
                                is io.zer0.muse.automation.localadb.LocalAdbDiscovery.Result.Found -> {
                                    port = result.port.toString()
                                    R.string.local_adb_port_found
                                }
                                io.zer0.muse.automation.localadb.LocalAdbDiscovery.Result.NotFound -> R.string.local_adb_port_not_found
                                io.zer0.muse.automation.localadb.LocalAdbDiscovery.Result.Failed -> R.string.local_adb_discovery_failed
                            }
                        } },
                    )
                    MuseCapsuleButton(
                        text = stringResource(R.string.local_adb_connect),
                        enabled = !busy && wirelessSetting != WirelessSetting.OFF && LocalWirelessDebugging.validPort(port.toIntOrNull()),
                        onClick = { submit { debugging.connect(port.toIntOrNull()).messageRes() } },
                    )
                    MuseCapsuleButton(
                        text = stringResource(R.string.local_adb_pair_again),
                        enabled = !busy,
                        variant = IosCapsuleButtonVariant.Text,
                        onClick = {
                            notice = null
                            step = LocalAdbSetupStep.PAIR
                        },
                    )
                }
            }
            MuseCapsuleButton(
                text = stringResource(R.string.local_adb_forget),
                enabled = !busy,
                variant = IosCapsuleButtonVariant.Text,
                onClick = {
                    submit {
                        code = ""
                        pairPort = ""
                        port = ""
                        val result = debugging.forget()
                        if (result == SetupResult.FORGOTTEN) step = LocalAdbSetupStep.START
                        result.messageRes()
                    }
                },
            )
        }
        if (busy) {
            Text(stringResource(R.string.local_adb_busy), style = MaterialTheme.typography.bodyMedium)
        } else {
            notice?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun LocalAdbDigits(
    value: String,
    onValue: (String) -> Unit,
    @androidx.annotation.StringRes label: Int,
    enabled: Boolean,
    secret: Boolean = false,
) {
    MuseTextField(
        value = value,
        onValueChange = { input -> onValue(input.filter { it in '0'..'9' }.take(if (secret) 6 else 5)) },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.NumberPassword else KeyboardType.Number),
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
    )
}

@androidx.annotation.StringRes
private fun SetupResult.messageRes(): Int? = when (this) {
    SetupResult.PAIRED -> R.string.local_adb_pair_success
    SetupResult.CONNECTED -> null
    SetupResult.INVALID_INPUT -> R.string.local_adb_invalid_input
    SetupResult.DEBUGGING_OFF -> R.string.local_adb_switch_off
    SetupResult.NO_IDENTITY -> R.string.local_adb_not_paired
    SetupResult.SHELL_UNAVAILABLE -> R.string.local_adb_shell_unavailable
    SetupResult.PAIR_REJECTED -> R.string.local_adb_pair_rejected
    SetupResult.PAIR_FAILED -> R.string.local_adb_pair_failed
    SetupResult.PAIR_TIMED_OUT -> R.string.local_adb_pair_timed_out
    SetupResult.CONNECT_FAILED -> R.string.local_adb_connect_failed
    SetupResult.CONNECT_TIMED_OUT -> R.string.local_adb_connect_timed_out
    SetupResult.FORGET_FAILED -> R.string.local_adb_forget_failed
    SetupResult.FORGOTTEN -> R.string.local_adb_forgotten
}
