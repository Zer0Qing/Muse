package io.zer0.muse.tools

/**
 * P1-3b 拆域：系统/设备工具注册器。
 *
 * 注册 screen_time / open_system_setting / toggle_wifi / toggle_bluetooth /
 * send_email / get_battery_info / get_recent_notifications / open_url /
 * list_installed_apps / get_network_info / get_storage_info / get_memory_info /
 * get_display_info / get_cpu_info / get_sensors_list / get_brightness /
 * set_brightness / get_volume / set_volume / toggle_flashlight / vibrate /
 * get_foreground_app / get_wifi_info / get_bluetooth_devices。
 * 实现位于 [SystemToolsImpl.kt]。
 */
class SystemToolsRegistrar(
    private val context: android.content.Context,
    private val toolRegistry: ToolRegistry,
) {
    private val impl = SystemToolsImpl(context)

    init {
        registerAll()
    }

    fun registerAll() {
        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "screen_time",
                description = "获取今日各应用屏幕使用时间统计(前 10 名)。需要 PACKAGE_USAGE_STATS 权限。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.NORMAL,
            ),
        ) { impl.execScreenTime(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "open_system_setting",
                description = "打开系统设置页,支持分类跳转。",
                parameters = mapOf("category" to "设置分类: wifi/bluetooth/display/sound/app_settings 等,默认 settings"),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.NORMAL,
            ),
        ) { args -> impl.execOpenSystemSetting(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "toggle_wifi",
                // A-02: 与实现对齐 — enabled 直接指定目标状态;不传则只读查询当前状态
                // (Android 10+ 无法程序化翻转 WiFi,删除"翻转"承诺)
                description = "开关 WiFi。enabled 传 true 开启 / false 关闭;不传则查询当前状态。开启/关闭需跳系统设置页由用户确认。",
                parameters = mapOf("enabled" to "true=开启 / false=关闭;不传则查询当前状态(兼容参数 action: on/off/status)"),
                required = emptySet(),
                category = "built-in",
                // P0-3: 与 ToolPermissionResolver 显式表一致(HIGH)— 不可逆系统状态变更
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args -> impl.execToggleWifi(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "toggle_bluetooth",
                // A-02: 与实现对齐,删除"翻转"承诺
                description = "开关蓝牙。enabled 传 true 开启 / false 关闭;不传则查询当前状态。Android 10+ 需跳系统设置页由用户确认。",
                parameters = mapOf("enabled" to "true=开启 / false=关闭;不传则查询当前状态(兼容参数 action: on/off/status)"),
                required = emptySet(),
                category = "built-in",
                // P0-3: 与 ToolPermissionResolver 显式表一致(HIGH)— 不可逆系统状态变更
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args -> impl.execToggleBluetooth(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "send_email",
                description = "通过系统邮件应用发送邮件。",
                parameters = mapOf(
                    "to" to "收件人邮箱,多个用逗号分隔",
                    "subject" to "主题",
                    "body" to "正文",
                ),
                required = setOf("to"),
                category = "built-in",
                // P0-3: 与 ToolPermissionResolver 显式表一致(HIGH)— 跨设备通讯副作用
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args -> impl.execSendEmail(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_battery_info",
                description = "获取电池电量与充电状态。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetBatteryInfo(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_recent_notifications",
                description = "获取最近收到的应用通知。需要通知使用权。",
                parameters = mapOf(
                    "limit" to "返回数量,默认 20",
                    "package_name" to "按包名过滤",
                    "query" to "按应用包名、应用名称、标题、渠道或正文搜索",
                    "unread_only" to "true/false,只返回 Muse 中尚未查看的通知",
                    "active_only" to "true/false,只返回当前仍在系统通知栏中的通知",
                ),
                required = emptySet(),
                parameterTypes = mapOf("limit" to "integer"),
                category = "built-in",
                riskLevel = ToolRiskLevel.NORMAL,
            ),
        ) { args -> impl.execGetRecentNotifications(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "open_url",
                description = "在系统浏览器中打开 URL。",
                parameters = mapOf("url" to "http/https 链接"),
                required = setOf("url"),
                category = "built-in",
                // P0-3: 与 ToolPermissionResolver 显式表一致(HIGH)— 外链隐私风险
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args -> impl.execOpenUrl(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "list_installed_apps",
                description = "列出已安装应用,支持过滤与数量限制。",
                parameters = mapOf(
                    "filter" to "名称过滤关键字",
                    "limit" to "返回数量,默认 20",
                    "include_system" to "是否包含系统应用",
                ),
                required = emptySet(),
                parameterTypes = mapOf("limit" to "integer"),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
                hiddenFromSchema = true,
            ),
        ) { args -> impl.execListInstalledApps(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_network_info",
                description = "获取当前网络连接信息。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetNetworkInfo(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_storage_info",
                description = "获取存储空间使用情况。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetStorageInfo(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_memory_info",
                description = "获取内存使用情况。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetMemoryInfo(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_display_info",
                description = "获取屏幕分辨率与刷新率等信息。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetDisplayInfo(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_cpu_info",
                description = "获取 CPU 型号与核心数等信息。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetCpuInfo(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_sensors_list",
                description = "列出设备可用传感器。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { args -> impl.execGetSensorsList(args) }

        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = "get_brightness",
                description = "获取系统保存的亮度值和自动/手动模式。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetBrightness() }

        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = "set_brightness",
                description = "设置系统亮度，需要在 Android 设置中允许 Muse 修改系统设置。" +
                    "auto=true 启用自动亮度；只传 auto=false 切至手动；传 value 设置指定的手动亮度。",
                parameters = mapOf(
                    "value" to "手动亮度 0–255，启用自动亮度时忽略",
                    "auto" to "true 为自动，false 为手动",
                ),
                parameterTypes = mapOf("value" to "integer", "auto" to "boolean"),
                required = emptySet(),
                category = "built-in",
                // P0-3: 与 ToolPermissionResolver 显式表一致(HIGH)— 不可逆系统状态变更
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args -> impl.execSetBrightness(args) }

        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = "get_volume",
                description = "获取指定音频流音量。",
                parameters = mapOf("stream" to "music/ring/alarm/notification/call/system"),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { args -> impl.execGetVolume(args) }

        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = "set_volume",
                description = "设置指定音频流音量。要求百分比时同时传 percent=true。",
                parameters = mapOf(
                    "value" to "设备音量档位。percent=true 时为 0–100 的百分比",
                    "stream" to "music/ring/alarm/notification/call/system，默认 music",
                    "percent" to "是否按百分比解释 value，默认 false",
                ),
                parameterTypes = mapOf("value" to "integer", "percent" to "boolean"),
                required = setOf("value"),
                category = "built-in",
                // P0-3: 与 ToolPermissionResolver 显式表一致(HIGH)— 不可逆系统状态变更
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args -> impl.execSetVolume(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "toggle_flashlight",
                // A-02: 与实现对齐 — enabled 直接指定目标状态;不传则查询本会话最后已知状态
                description = "开关手电筒(需相机权限)。enabled 传 true 开启 / false 关闭;不传则查询当前状态。",
                parameters = mapOf("enabled" to "true=开启 / false=关闭;不传则查询状态(兼容参数 action: on/off/status)"),
                required = emptySet(),
                category = "built-in",
                // P0-3: 与 ToolPermissionResolver 显式表一致(HIGH)— 不可逆系统状态变更
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args -> impl.execToggleFlashlight(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "vibrate",
                description = "触发设备振动。",
                parameters = mapOf(
                    "duration_ms" to "振动时长,默认 500",
                    "repeat" to "是否重复",
                ),
                required = emptySet(),
                parameterTypes = mapOf("duration_ms" to "integer"),
                category = "built-in",
                riskLevel = ToolRiskLevel.NORMAL,
            ),
        ) { args -> impl.execVibrate(args) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_foreground_app",
                description = "获取当前前台应用包名。需要使用统计权限。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.NORMAL,
            ),
        ) { impl.execGetForegroundApp(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_wifi_info",
                description = "获取当前 WiFi 连接信息。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetWifiInfo(emptyMap()) }

        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = "get_bluetooth_devices",
                description = "获取已配对蓝牙设备列表。",
                parameters = emptyMap(),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { impl.execGetBluetoothDevices(emptyMap()) }
    }
}
