package io.zer0.muse.tools

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.StringRes
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.notification.MuseNotificationListenerService
import io.zer0.muse.ui.theme.MuseDateFormats
import io.zer0.muse.util.MusePatterns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * P1-3b 拆域：系统/设备工具实现（从 ToolRegistry.kt 迁移）。
 * 由 SystemToolsRegistrar 注册到 ToolRegistry。
 */
class SystemToolsImpl(
    private val context: Context,
    private val canWriteSettings: (Context) -> Boolean = Settings.System::canWrite,
) {
    private val fmtTimeMin = ThreadLocal.withInitial { SimpleDateFormat(MuseDateFormats.TIME_SHORT, Locale.getDefault()) }
    private val controls = Mutex()

    // ── 系统控制与邮件工具实现(5 个)──────────────────────────────────────

    /**
     * 打开系统设置页:支持通过 category 跳转到具体设置项(wifi/bluetooth/display 等)。
     * app_settings 分类会附带本应用包名,直达应用详情页。无需运行时权限。
     */
    suspend fun execOpenSystemSetting(args: Map<String, String>): String {
        val category = args["category"] ?: "settings"
        val intent = android.content.Intent().apply {
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
            action = android.provider.Settings.ACTION_SETTINGS
            when (category) {
                "wifi" -> action = android.provider.Settings.ACTION_WIFI_SETTINGS
                "bluetooth" -> action = android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                "display" -> action = android.provider.Settings.ACTION_DISPLAY_SETTINGS
                "sound" -> action = android.provider.Settings.ACTION_SOUND_SETTINGS
                "location" -> action = android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
                "app_settings" -> action = android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                "battery" -> action = android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                "storage" -> action = android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS
                "security" -> action = android.provider.Settings.ACTION_SECURITY_SETTINGS
                "date_time" -> action = android.provider.Settings.ACTION_DATE_SETTINGS
                // 默认打开设置主页
            }
            if (category == "app_settings") {
                data = android.net.Uri.fromParts("package", context.packageName, null)
            }
        }
        return try {
            context.startActivity(intent)
            context.getString(R.string.tool_setting_opened, category)
        } catch (e: Exception) {
            context.getString(R.string.tool_setting_open_failed, e.message ?: "")
        }
    }

    /**
     * A-02: toggle 类工具统一参数解析 — 兼容 action(on/off/status) 与 enabled(true/false)。
     *
     * 两者都未提供时返回 "status"(只读查询)。不做"翻转"——Android 10+ 无法程序化
     * 翻转 WiFi/蓝牙开关,如实返回状态引导,删除工具描述中的"翻转"承诺。
     */
    private fun resolveToggleAction(args: Map<String, String>): String {
        val action = args["action"]?.lowercase()
        if (action == "on" || action == "off" || action == "status") return action
        return when (args["enabled"]?.toBooleanStrictOrNull()) {
            true -> "on"
            false -> "off"
            null -> "status"
        }
    }

    /**
     * 开关 WiFi:Android 10+ 无法直接 toggle(WifiManager.setWifiEnabled 已废弃)。
     * action=status 读取当前状态;action=on/off 跳 WiFi 设置页让用户手动操作。
     * 需 ACCESS_WIFI_STATE(读状态,普通权限,无需运行时申请)。
     */
    suspend fun execToggleWifi(args: Map<String, String>): String {
        val action = resolveToggleAction(args)
        val wifiManager = context.getSystemService(android.content.Context.WIFI_SERVICE)
            as android.net.wifi.WifiManager
        return when (action) {
            "status" -> {
                val enabled = wifiManager.isWifiEnabled
                if (enabled) context.getString(R.string.tool_wifi_status_on) else context.getString(R.string.tool_wifi_status_off)
            }
            "on", "off" -> {
                // Android 10+ 无法直接开关,跳设置页
                val intent = android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS).apply {
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(intent)
                context.getString(R.string.tool_wifi_toggle_redirect)
            }
            else -> context.getString(R.string.tool_error_invalid_action)
        }
    }

    /**
     * 开关蓝牙:action=status 读状态;action=on 跳设置页(Android 10+ 无法直接开启);
     * action=off 直接调用 BluetoothAdapter.disable()(需 BLUETOOTH_ADMIN 权限)。
     *
     * M-TR4: Android 10+ 的 "off" 分支也跳转蓝牙设置页(与 wifi 行为对称),
     * 因为 BluetoothAdapter.disable() 在 Android 10+ 静默失败(不抛异常但不生效)。
     */
    @SuppressLint("MissingPermission")
    suspend fun execToggleBluetooth(args: Map<String, String>): String {
        val action = resolveToggleAction(args)
        val bluetoothManager = context.getSystemService(android.content.Context.BLUETOOTH_SERVICE)
            as android.bluetooth.BluetoothManager
        val adapter = bluetoothManager.adapter
        return when (action) {
            "status" -> {
                val enabled = adapter?.isEnabled == true
                if (enabled) context.getString(R.string.tool_bluetooth_status_on) else context.getString(R.string.tool_bluetooth_status_off)
            }
            "on" -> {
                // Android 10+ 无法直接开启,跳设置页
                val intent = android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(intent)
                context.getString(R.string.tool_bluetooth_on_redirect)
            }
            "off" -> {
                // M-TR4: Android 10+ 的 disable() 静默失败,跳设置页让用户手动关闭
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    val intent = android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    context.startActivity(intent)
                    context.getString(R.string.tool_bluetooth_off_redirect)
                } else {
                    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
                        context.checkSelfPermission(
                            android.Manifest.permission.BLUETOOTH_CONNECT,
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        adapter?.disable()
                    }
                    context.getString(R.string.tool_bluetooth_turning_off)
                }
            }
            else -> context.getString(R.string.tool_error_invalid_action)
        }
    }

    /**
     * 发送邮件:通过 ACTION_SENDTO + mailto: 打开邮件应用,预填收件人/主题/正文。
     * 多个收件人用逗号分隔。无邮件应用时返回错误提示。
     */
    suspend fun execSendEmail(args: Map<String, String>): String {
        val to = args["to"] ?: return context.getString(R.string.tool_error_missing_to)
        // L-TR9: 校验收件人邮箱格式(简单正则,多收件人逐个校验)
        val recipients = to.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (recipients.isEmpty()) return context.getString(R.string.tool_email_recipients_empty)
        val invalid = recipients.filter { !MusePatterns.EMAIL_REGEX.matches(it) }
        if (invalid.isNotEmpty()) {
            return context.getString(R.string.tool_email_invalid, invalid.joinToString(", "))
        }
        val subject = args["subject"] ?: ""
        val body = args["body"] ?: ""
        val intent = android.content.Intent(android.content.Intent.ACTION_SENDTO).apply {
            data = android.net.Uri.parse("mailto:")
            putExtra(android.content.Intent.EXTRA_EMAIL, recipients.toTypedArray())
            if (subject.isNotBlank()) putExtra(android.content.Intent.EXTRA_SUBJECT, subject)
            if (body.isNotBlank()) putExtra(android.content.Intent.EXTRA_TEXT, body)
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return try {
            context.startActivity(intent)
            context.getString(R.string.tool_email_opened, to)
        } catch (e: Exception) {
            context.getString(R.string.tool_email_not_found, e.message ?: "")
        }
    }

    /**
     * 获取电池信息:电量百分比(BATTERY_PROPERTY_CAPACITY)+ 充电状态(isCharging)。
     * 无需运行时权限(BatteryManager 系统服务可直接读取)。
     */
    suspend fun execGetBatteryInfo(_args: Map<String, String>): String {
        val batteryManager = context.getSystemService(android.content.Context.BATTERY_SERVICE)
            as android.os.BatteryManager
        val level = batteryManager.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = batteryManager.isCharging
        return context.getString(
            R.string.tool_battery_info,
            level,
            if (charging) context.getString(R.string.tool_battery_charging) else context.getString(R.string.tool_battery_not_charging),
        )
    }

    /**
     * P2: 获取最近收到的应用通知。
     * 依赖 MuseNotificationListenerService 静态采集;未授权时返回引导提示。
     */
    suspend fun execGetRecentNotifications(args: Map<String, String>): String {
        val limit = args["limit"]?.toIntOrNull()?.takeIf { it > 0 } ?: 20
        val pkg = args["package_name"]?.takeIf { it.isNotBlank() }
        val query = args["query"]?.takeIf { it.isNotBlank() }
        val unreadOnly = args["unread_only"]?.trim()?.equals("true", ignoreCase = true) == true
        val activeOnly = args["active_only"]?.trim()?.equals("true", ignoreCase = true) == true
        val records = MuseNotificationListenerService.getRecent(limit, pkg, query, unreadOnly, activeOnly)
        return if (records.isEmpty()) {
            if (MuseNotificationListenerService.isConnected()) {
                context.getString(R.string.tool_no_notifications)
            } else {
                context.getString(R.string.tool_notification_not_connected)
            }
        } else {
            val fmt = fmtTimeMin.get() ?: SimpleDateFormat(MuseDateFormats.TIME_SHORT, Locale.getDefault())
            records.joinToString("\n") { r ->
                val time = fmt.format(Date(r.timestamp))
                val source = r.appLabel.takeIf { it.isNotBlank() && it != r.packageName } ?: r.packageName
                val state = if (r.isActive) "active" else "removed"
                "[$source] $time ${r.title}: ${r.text} ($state)"
            }
        }
    }

    /** 打开 URL:校验 scheme 后用系统浏览器打开。 */
    suspend fun execOpenUrl(args: Map<String, String>): String {
        val url = args["url"]?.takeIf { it.isNotBlank() }
            ?: return context.getString(R.string.tool_missing_param_url)
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return context.getString(R.string.tool_open_url_invalid_scheme)
        }
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return resultOf {
            context.startActivity(intent)
            context.getString(R.string.tool_url_opened, url)
        }.onError { msg, _ -> Logger.w("ToolRegistry", "打开 URL 失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_open_url_failed, url)
    }

    /** 列出已安装应用,支持过滤、限制数量、是否包含系统应用。 */
    suspend fun execListInstalledApps(args: Map<String, String>): String {
        val filter = args["filter"]?.takeIf { it.isNotBlank() }?.lowercase()
        val limit = args["limit"]?.toIntOrNull()?.takeIf { it > 0 } ?: 20
        val includeSystem = args["include_system"]?.toBoolean() ?: false
        val pm = context.packageManager
        return resultOf {
            val apps = pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
            val sb = StringBuilder(context.getString(R.string.tool_installed_apps_header, apps.size))
            var count = 0
            for (app in apps) {
                if (!includeSystem && (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) continue
                val label = pm.getApplicationLabel(app).toString()
                val pkg = app.packageName
                if (filter != null && !label.lowercase().contains(filter) && !pkg.lowercase().contains(filter)) continue
                sb.appendLine(context.getString(R.string.tool_installed_apps_item, label, pkg))
                count++
                if (count >= limit) break
            }
            if (count == 0) context.getString(R.string.tool_installed_apps_empty) else sb.toString().trimEnd()
        }.onError { msg, _ -> Logger.w("ToolRegistry", "列出已安装应用失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_installed_apps_failed)
    }

    /** 获取当前网络连接信息。 */
    suspend fun execGetNetworkInfo(_args: Map<String, String>): String {
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as android.net.ConnectivityManager
        val activeNetwork = cm.activeNetwork
        val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val connected = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val type = when {
            caps == null -> "无网络"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "蜂窝数据"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            else -> "其他"
        }
        val metered = cm.isActiveNetworkMetered
        return context.getString(
            R.string.tool_network_info,
            if (connected) context.getString(R.string.tool_yes) else context.getString(R.string.tool_no),
            type,
            if (metered) context.getString(R.string.tool_yes) else context.getString(R.string.tool_no),
        )
    }

    // ── v1.136: 批量新增系统/设备/编码工具 ───────────────────────────────────

    /** 获取内部存储空间信息。 */
    suspend fun execGetStorageInfo(_args: Map<String, String>): String {
        return resultOf {
            val stat = android.os.StatFs(context.filesDir.path)
            val total = stat.totalBytes
            val free = stat.freeBytes
            context.getString(R.string.tool_storage_info, formatBytes(total), formatBytes(total - free), formatBytes(free))
        }.onError { msg, _ -> Logger.w("ToolRegistry", "获取存储信息失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_installed_apps_failed)
    }

    /** 获取内存(RAM)信息。 */
    suspend fun execGetMemoryInfo(_args: Map<String, String>): String {
        return resultOf {
            val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            context.getString(
                R.string.tool_memory_info,
                formatBytes(info.totalMem),
                formatBytes(info.availMem),
                formatBytes(info.threshold),
                if (info.lowMemory) context.getString(R.string.tool_yes) else context.getString(R.string.tool_no),
            )
        }.onError { msg, _ -> Logger.w("ToolRegistry", "获取内存信息失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_installed_apps_failed)
    }

    /** 获取屏幕分辨率、密度、刷新率。 */
    @Suppress("DEPRECATION")
    suspend fun execGetDisplayInfo(_args: Map<String, String>): String {
        return resultOf {
            val wm = context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
            val metrics = android.util.DisplayMetrics()
            wm.defaultDisplay.getMetrics(metrics)
            val refreshRate = wm.defaultDisplay.refreshRate
            context.getString(
                R.string.tool_display_info,
                metrics.widthPixels,
                metrics.heightPixels,
                metrics.densityDpi,
                metrics.density,
                refreshRate,
            )
        }.onError { msg, _ -> Logger.w("ToolRegistry", "获取屏幕信息失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_installed_apps_failed)
    }

    /** 获取 CPU 型号与核心数。 */
    suspend fun execGetCpuInfo(_args: Map<String, String>): String {
        return resultOf {
            val processor = readProcCpuField("Hardware") ?: readProcCpuField("Processor") ?: "未知"
            val cores = Runtime.getRuntime().availableProcessors()
            context.getString(R.string.tool_cpu_info, processor, cores)
        }.onError { msg, _ -> Logger.w("ToolRegistry", "获取 CPU 信息失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_installed_apps_failed)
    }

    /** 获取设备传感器列表。 */
    suspend fun execGetSensorsList(args: Map<String, String>): String {
        val limit = args["limit"]?.toIntOrNull()?.takeIf { it > 0 } ?: 30
        return resultOf {
            val sm = context.getSystemService(android.content.Context.SENSOR_SERVICE) as android.hardware.SensorManager
            val sensors = sm.getSensorList(android.hardware.Sensor.TYPE_ALL)
            if (sensors.isNullOrEmpty()) return@resultOf context.getString(R.string.tool_sensors_empty)
            val sb = StringBuilder(context.getString(R.string.tool_sensors_header, sensors.size))
            sensors.take(limit).forEach {
                sb.appendLine(context.getString(R.string.tool_sensors_item, it.name, it.vendor, it.version))
            }
            sb.toString().trimEnd()
        }.onError { msg, _ -> Logger.w("ToolRegistry", "获取传感器列表失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_installed_apps_failed)
    }

    suspend fun execSetBrightness(args: Map<String, String>): ToolOutcome = controls.withLock {
        val auto = args["auto"]?.let { it.trim().lowercase().toBooleanStrictOrNull() ?: return@withLock invalidControl("auto") }
        val value = if (auto == true) null else args["value"]?.let {
            it.trim().toIntOrNull()?.takeIf { level -> level in 0..255 } ?: return@withLock invalidControl("value")
        }
        if (auto == null && value == null) {
            return@withLock controlError(R.string.tool_brightness_missing, "invalid_arguments")
        }

        controlResult("brightness write", R.string.tool_brightness_write_failed) {
            if (!canWriteSettings(context)) return@controlResult brightnessPermission()
            val cr = context.contentResolver
            val before = readBrightnessState()
            val targetMode = if (auto == true) {
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            } else {
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            }
            if (value != null && before.value != value &&
                !Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, value)
            ) {
                return@controlResult brightnessUnconfirmed(readBrightnessState())
            }
            if (before.mode != targetMode && !Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, targetMode)) {
                return@controlResult brightnessUnconfirmed(readBrightnessState())
            }
            val after = readBrightnessState()
            if (after.mode != targetMode || (value != null && after.value != value)) {
                return@controlResult brightnessUnconfirmed(after)
            }
            val message = when {
                auto == true -> context.getString(R.string.tool_brightness_auto_set)
                value != null -> context.getString(R.string.tool_brightness_set, value)
                else -> context.getString(R.string.tool_brightness_manual_set)
            }
            val suffix = if (value != null && before.value in 0..255) {
                context.getString(R.string.tool_write_verified_transition, before.value, after.value)
            } else {
                context.getString(R.string.tool_write_verified)
            }
            ToolOutcome.ok(message + suffix, after.details())
        }
    }

    suspend fun execGetBrightness(): ToolOutcome = controlResult("brightness read", R.string.tool_brightness_read_failed) {
        val state = readBrightnessState()
        val label = brightnessModeLabel(state.mode)
        if (state.value !in 0..255 || label == null) {
            return@controlResult controlError(R.string.tool_brightness_read_failed, "brightness_unavailable")
        }
        ToolOutcome.ok(context.getString(R.string.tool_brightness_info, state.value, label), state.details())
    }

    private data class Brightness(val value: Int, val mode: Int) {
        fun details() = mapOf("brightness" to value, "mode" to mode)
    }

    private fun readBrightnessState(): Brightness {
        val cr = context.contentResolver
        return Brightness(
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1),
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, -1),
        )
    }

    private fun brightnessModeLabel(mode: Int): String? = when (mode) {
        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC -> context.getString(R.string.tool_brightness_auto)
        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL -> context.getString(R.string.tool_brightness_manual)
        else -> null
    }

    private fun brightnessPermission() = controlError(R.string.tool_brightness_write_permission, "write_settings_required")

    private fun brightnessUnconfirmed(state: Brightness): ToolOutcome {
        val mode = brightnessModeLabel(state.mode)
        val detail = if (state.value in 0..255 && mode != null) {
            "\n" + context.getString(R.string.tool_brightness_info, state.value, mode)
        } else {
            ""
        }
        return ToolOutcome.error(
            context.getString(R.string.tool_brightness_write_failed) + detail,
            state.details() + ("errorType" to "brightness_unconfirmed"),
        )
    }

    suspend fun execGetVolume(args: Map<String, String>): ToolOutcome =
        controlResult("volume read", R.string.tool_volume_read_failed) {
            val stream = resolveAudioStream(args["stream"]) ?: return@controlResult invalidControl("stream")
            val am = context.getSystemService(AudioManager::class.java)
                ?: return@controlResult controlError(R.string.tool_volume_read_failed, "audio_unavailable")
            val (type, label) = stream
            val min = streamMinVolume(am, type)
            val max = am.getStreamMaxVolume(type)
            if (min > max) return@controlResult controlError(R.string.tool_volume_read_failed, "audio_unavailable")
            val current = am.getStreamVolume(type)
            ToolOutcome.ok(
                context.getString(R.string.tool_volume_info, label, current, max),
                mapOf("index" to current, "min" to min, "max" to max, "fixed" to am.isVolumeFixed),
            )
        }

    suspend fun execSetVolume(args: Map<String, String>): ToolOutcome = controls.withLock {
        val stream = resolveAudioStream(args["stream"]) ?: return@withLock invalidControl("stream")
        val raw = args["value"] ?: return@withLock controlError(R.string.tool_volume_missing, "invalid_arguments")
        val value = raw.trim().toIntOrNull() ?: return@withLock invalidControl("value")
        val percent = args["percent"]?.let {
            it.trim().lowercase().toBooleanStrictOrNull() ?: return@withLock invalidControl("percent")
        } ?: false
        if (percent && value !in 0..100) return@withLock invalidControl("value")

        controlResult("volume write", R.string.tool_volume_write_failed) {
            val am = context.getSystemService(AudioManager::class.java)
                ?: return@controlResult controlError(R.string.tool_volume_read_failed, "audio_unavailable")
            val (type, label) = stream
            val min = streamMinVolume(am, type)
            val max = am.getStreamMaxVolume(type)
            if (min > max) return@controlResult controlError(R.string.tool_volume_read_failed, "audio_unavailable")
            val target = if (percent) min + ((max.toLong() - min) * value / 100).toInt() else value.coerceIn(min, max)
            val before = am.getStreamVolume(type)
            if (before != target && am.isVolumeFixed) return@controlResult controlError(R.string.tool_volume_fixed, "volume_fixed")
            if (before != target) {
                try {
                    am.setStreamVolume(type, target, AudioManager.FLAG_SHOW_UI)
                } catch (failure: SecurityException) {
                    Logger.w("SystemTools", "Android blocked the volume change: ${failure.javaClass.simpleName}")
                    return@controlResult controlError(R.string.tool_volume_policy_denied, "volume_policy_denied")
                }
            }
            val after = am.getStreamVolume(type)
            val details = mapOf("index" to after, "min" to min, "max" to max, "requestedIndex" to target)
            if (after != target) {
                return@controlResult ToolOutcome.error(
                    context.getString(R.string.tool_write_not_applied, target, after),
                    details + ("errorType" to "volume_not_applied"),
                )
            }
            ToolOutcome.ok(
                context.getString(R.string.tool_volume_set, label, after, max) +
                    context.getString(R.string.tool_write_verified_transition, before, after),
                details,
            )
        }
    }

    private fun streamMinVolume(manager: AudioManager, stream: Int): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) manager.getStreamMinVolume(stream) else 0

    private suspend fun controlResult(action: String, @StringRes errorMessage: Int, block: () -> ToolOutcome): ToolOutcome =
        withContext(Dispatchers.IO) {
            resultOf(block).onError { _, failure ->
                Logger.w("SystemTools", "System service failed during $action: ${failure?.javaClass?.simpleName}")
            }.getOrNull() ?: controlError(errorMessage, "system_control_failed")
        }

    private fun invalidControl(field: String) = ToolOutcome.error(
        context.getString(R.string.err_invalid_argument),
        mapOf("errorType" to "invalid_arguments", "parameter" to field),
    )

    private fun controlError(@StringRes resource: Int, code: String) = ToolOutcome.error(
        context.getString(resource),
        mapOf("errorType" to code),
    )

    /** 开关手电筒。A-02: 支持 enabled 参数;status 返回本会话最后已知状态(如实,不再恒"是")。 */
    suspend fun execToggleFlashlight(args: Map<String, String>): String {
        val action = resolveToggleAction(args)
        return resultOf {
            val cm = context.getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val cameraId = cm.cameraIdList.firstOrNull()
                ?: return@resultOf context.getString(R.string.tool_flashlight_no_camera)
            val hasFlash = cm.getCameraCharacteristics(cameraId)
                .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) return@resultOf context.getString(R.string.tool_flashlight_unavailable)
            when (action) {
                "on" -> torchWriteResult(cm, cameraId, desired = true)
                "off" -> torchWriteResult(cm, cameraId, desired = false)
                // 状态必须问系统：进程内记忆在重启后与真实状态脱节（P1-01 的原始问题）。
                "status" -> when (queryTorchState(cm, cameraId)) {
                    true -> context.getString(R.string.tool_flashlight_state, context.getString(R.string.tool_yes))
                    false -> context.getString(R.string.tool_flashlight_state, context.getString(R.string.tool_no))
                    null -> context.getString(R.string.tool_flashlight_state_unknown)
                }
                else -> context.getString(R.string.tool_flashlight_invalid_action)
            }
        }.onError { msg, _ -> Logger.w("ToolRegistry", "手电筒操作失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_flashlight_unavailable)
    }

    /**
     * 开关手电，并把结果与**系统回报的真实状态**对齐。
     *
     * 之前只把"我调用过 setTorchMode"写进内存字段就报成功；相机被占用、系统拒绝、
     * 或进程重启后字段与真实状态脱节，用户都会看到一个假的"已打开"。
     */
    private suspend fun torchWriteResult(cm: android.hardware.camera2.CameraManager, cameraId: String, desired: Boolean): String {
        val base = if (desired) R.string.tool_flashlight_on else R.string.tool_flashlight_off
        cm.setTorchMode(cameraId, desired)
        val actual = queryTorchState(cm, cameraId)
        return context.getString(base) + context.getString(torchResultSuffixRes(desired, actual))
    }

    /**
     * 手电结果的措辞：**只有系统回报的状态与请求一致，才算"已确认生效"**。
     *
     * 抽成纯函数是为了能在没有相机的测试环境里验证这条规则 —— 否则它只能靠人读代码相信。
     */
    internal fun torchResultSuffixRes(desired: Boolean, actual: Boolean?): Int =
        if (actual == desired) R.string.tool_write_verified else R.string.tool_write_unverified

    /**
     * 查询手电真实状态。
     *
     * CameraManager 没有同步 getter：**注册回调时系统会立刻回报当前状态**，
     * 所以"注册 + 等一次回调"就是查询。超时返回 null —— 宁可说未知，
     * 也不要拿进程内记忆冒充系统状态。
     */
    private suspend fun queryTorchState(cm: android.hardware.camera2.CameraManager, cameraId: String): Boolean? =
        withTimeoutOrNull(TORCH_STATE_TIMEOUT_MS) {
            val state = CompletableDeferred<Boolean>()
            val callback = object : android.hardware.camera2.CameraManager.TorchCallback() {
                override fun onTorchModeChanged(id: String, enabled: Boolean) {
                    if (id == cameraId) state.complete(enabled)
                }

                override fun onTorchModeUnavailable(id: String) {
                    if (id == cameraId) state.complete(false)
                }
            }
            cm.registerTorchCallback(callback, null)
            try {
                state.await()
            } finally {
                runCatching { cm.unregisterTorchCallback(callback) }
            }
        }

    companion object {
        /** 查询手电状态的回调等待上限：CameraManager 注册时会立刻回报，正常是毫秒级。 */
        private const val TORCH_STATE_TIMEOUT_MS = 400L
    }

    /** 控制设备振动。 */
    @Suppress("DEPRECATION")
    suspend fun execVibrate(args: Map<String, String>): String {
        val duration = args["duration_ms"]?.toLongOrNull()?.coerceIn(1, 3000) ?: 300
        return resultOf {
            val vibrator = context.getSystemService(android.content.Context.VIBRATOR_SERVICE) as android.os.Vibrator
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    android.os.VibrationEffect.createOneShot(duration, android.os.VibrationEffect.DEFAULT_AMPLITUDE),
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(duration)
            }
            context.getString(R.string.tool_vibrate, duration)
        }.onError { msg, _ -> Logger.w("ToolRegistry", "振动失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_installed_apps_failed)
    }

    /** 获取当前/最近前台应用包名。 */
    suspend fun execGetForegroundApp(_args: Map<String, String>): String {
        return resultOf {
            val usm = context.getSystemService(android.content.Context.USAGE_STATS_SERVICE)
                as android.app.usage.UsageStatsManager
            val end = System.currentTimeMillis()
            val start = end - 60_000
            val stats = usm.queryUsageStats(android.app.usage.UsageStatsManager.INTERVAL_DAILY, start, end)
            val recent = stats?.maxByOrNull { it.lastTimeUsed }
            context.getString(R.string.tool_foreground_app, recent?.packageName ?: "未知")
        }.onError { msg, _ -> Logger.w("ToolRegistry", "获取前台应用失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_foreground_app_unknown)
    }

    /** 获取当前连接的 WiFi 信息。 */
    @Suppress("DEPRECATION")
    suspend fun execGetWifiInfo(_args: Map<String, String>): String {
        return resultOf {
            val wm = context.getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager

            @Suppress("DEPRECATION")
            val info = wm.connectionInfo
            val ssid = info.ssid?.removeSurrounding("\"") ?: "未知"
            val bssid = info.bssid ?: "未知"
            val level = android.net.wifi.WifiManager.calculateSignalLevel(info.rssi, 5)

            @Suppress("DEPRECATION")
            val ip = android.text.format.Formatter.formatIpAddress(info.ipAddress)
            context.getString(R.string.tool_wifi_info, ssid, bssid, level, ip)
        }.onError { msg, _ -> Logger.w("ToolRegistry", "获取 WiFi 信息失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_wifi_unavailable)
    }

    /** 获取已配对蓝牙设备列表。 */
    @Suppress("DEPRECATION")
    suspend fun execGetBluetoothDevices(_args: Map<String, String>): String {
        return resultOf {
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                ?: return@resultOf context.getString(R.string.tool_bluetooth_unsupported)
            val stateLabel = if (adapter.isEnabled) {
                context.getString(R.string.tool_bluetooth_enabled)
            } else {
                context.getString(R.string.tool_bluetooth_disabled)
            }
            val devices = adapter.bondedDevices ?: emptySet()
            if (devices.isEmpty()) {
                "$stateLabel\n${context.getString(R.string.tool_bluetooth_empty)}"
            } else {
                val sb = StringBuilder(stateLabel)
                sb.appendLine()
                sb.appendLine(context.getString(R.string.tool_bluetooth_header, devices.size))
                devices.forEach {
                    sb.appendLine(context.getString(R.string.tool_bluetooth_item, it.name ?: "未知", it.address))
                }
                sb.toString().trimEnd()
            }
        }.onError { msg, _ -> Logger.w("ToolRegistry", "获取蓝牙设备失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_bluetooth_unsupported)
    }

    /** 打开拨号界面并预填手机号。 */
    suspend fun execMakePhoneCall(args: Map<String, String>): String {
        val phone = args["phone"]?.takeIf { it.isNotBlank() }
            ?: return context.getString(R.string.tool_phone_call_missing)
        val intent = android.content.Intent(android.content.Intent.ACTION_DIAL, android.net.Uri.parse("tel:$phone")).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return resultOf {
            context.startActivity(intent)
            context.getString(R.string.tool_phone_call_opened, phone)
        }.onError { msg, _ -> Logger.w("ToolRegistry", "打开拨号失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_open_url_failed, phone)
    }

    /** 打开地图应用。 */
    suspend fun execOpenMaps(args: Map<String, String>): String {
        val query = args["query"]
        val lat = args["lat"]
        val lng = args["lng"]
        val uri = if (!lat.isNullOrBlank() && !lng.isNullOrBlank()) {
            val label = if (!query.isNullOrBlank()) android.net.Uri.encode(query) else "$lat,$lng"
            "geo:$lat,$lng?q=$lat,$lng($label)"
        } else if (!query.isNullOrBlank()) {
            "geo:0,0?q=${android.net.Uri.encode(query)}"
        } else {
            return context.getString(R.string.tool_maps_missing)
        }
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri)).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return resultOf {
            context.startActivity(intent)
            context.getString(R.string.tool_maps_opened, uri)
        }.onError { msg, _ -> Logger.w("ToolRegistry", "打开地图失败: $msg") }
            .getOrNull() ?: context.getString(R.string.tool_open_url_failed, uri)
    }

    // ── 辅助函数 ─────────────────────────────────────────────────────────────

    /** 把字节数格式化为人类可读字符串。 */
    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unitIndex = 0
        while (value >= 1024 && unitIndex < units.size - 1) {
            value /= 1024
            unitIndex++
        }
        return String.format(Locale.getDefault(), "%.2f %s", value, units[unitIndex])
    }

    /** 从 /proc/cpuinfo 读取指定字段。 */
    fun readProcCpuField(key: String): String? {
        return try {
            java.io.File("/proc/cpuinfo").useLines { lines ->
                lines.mapNotNull { line ->
                    val parts = line.split(":", limit = 2)
                    if (parts.size == 2 && parts[0].trim().equals(key, ignoreCase = true)) {
                        parts[1].trim()
                    } else {
                        null
                    }
                }.firstOrNull()
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 解析音频流类型。 */
    private fun resolveAudioStream(name: String?): Pair<Int, String>? {
        return when (name?.trim()?.lowercase()) {
            "ring", "ringtone" -> android.media.AudioManager.STREAM_RING to context.getString(R.string.tool_volume_stream_ring)
            "alarm" -> android.media.AudioManager.STREAM_ALARM to context.getString(R.string.tool_volume_stream_alarm)
            "notification" -> android.media.AudioManager.STREAM_NOTIFICATION to context.getString(R.string.tool_volume_stream_notification)
            "call", "voice_call" -> android.media.AudioManager.STREAM_VOICE_CALL to context.getString(R.string.tool_volume_stream_call)
            "system" -> android.media.AudioManager.STREAM_SYSTEM to context.getString(R.string.tool_volume_stream_system)
            null, "", "music", "media" -> AudioManager.STREAM_MUSIC to context.getString(R.string.tool_volume_stream_music)
            else -> null
        }
    }

    suspend fun execScreenTime(_args: Map<String, String>): String {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE)
            as android.app.usage.UsageStatsManager
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        val end = System.currentTimeMillis()
        val stats = usm.queryAndAggregateUsageStats(start, end)
        if (stats.isNullOrEmpty()) {
            return context.getString(R.string.tool_screen_time_unavailable)
        }
        val sorted = stats.values.sortedByDescending { it.totalTimeInForeground }
        val sb = StringBuilder(context.getString(R.string.tool_screen_time_header))
        val pm = context.packageManager
        for (stat in sorted.take(10)) {
            // M-TR1: 改用 resultOf{}(正确重抛 CancellationException)
            val name = resultOf {
                pm.getApplicationLabel(pm.getApplicationInfo(stat.packageName, 0)).toString()
            }.getOrNull() ?: stat.packageName
            val minutes = stat.totalTimeInForeground / 60000
            if (minutes > 0) {
                sb.appendLine(context.getString(R.string.tool_screen_time_item, name, minutes))
            }
        }
        return sb.toString().trimEnd()
    }
}
