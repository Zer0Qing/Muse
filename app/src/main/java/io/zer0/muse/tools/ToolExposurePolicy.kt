package io.zer0.muse.tools

import io.zer0.ai.core.ToolDefinition

/**
 * 主对话工具暴露策略。
 *
 * 根据用户最新消息判断本轮是否关闭工具、是否把 tool_choice 设为 required;
 * 实际工具授权仍由 ToolPermissionResolver 决定。
 */
object ToolExposurePolicy {
    /**
     * 判断当前请求是否适合关闭工具轮的重复推理。
     *
     * 简单、明确的工具请求不需要先写长篇思考或规划。
     */
    fun isSimpleToolRequest(userText: String): Boolean {
        val text = userText.trim()
        if (text.isBlank() || text.length > SIMPLE_REQUEST_MAX_CHARS) return false
        return !text.containsAny(COMPLEXITY_KEYWORDS)
    }

    /**
     * 判断用户是否明确要求执行动作。
     *
     * 只有出现工具/动作意图时才把 OpenAI tool_choice 设为 required。
     * 普通闲聊仍保持模型自由选择,避免为了“有工具”而调用无关工具。
     */

    /**
     * 用户明确要求只回答/列清单而不执行工具时，必须在请求层关闭工具。
     * 这条判断不能交给模型提示词，否则模型仍可能自行发出 tool call。
     */
    fun shouldDisableTools(userText: String): Boolean {
        val normalized = userText.trim().lowercase()
        if (normalized.isBlank()) return false
        return normalized.containsAny(NO_TOOL_KEYWORDS)
    }

    fun shouldRequireTool(userText: String, tools: List<ToolDefinition>): Boolean {
        if (tools.isEmpty() || shouldDisableTools(userText)) return false
        val normalized = userText.trim().lowercase()
        if (normalized.isBlank()) return false
        // v2.6.2（工具审计）: 强发 required 前先确认存在匹配能力的工具 ——
        // 旧实现只看关键词，相关工具被白名单/收窄过滤后会强迫模型从无关工具中选一个，
        // 增加无意义 tool call。这里要求至少有一个暴露工具命中同一族（或存在 MCP 工具）。
        if (normalized.containsAny(EXPLICIT_TOOL_KEYWORDS)) {
            return hasMatchingExposedTool(normalized, tools)
        }
        val hasMcpTools = tools.any { it.name.startsWith("mcp_") }
        return hasMcpTools &&
            !normalized.containsAny(QUESTION_KEYWORDS) &&
            normalized.containsAny(MCP_ACTION_KEYWORDS)
    }

    /** 暴露工具中是否存在与用户意图匹配的能力（同族命中 / 存在 MCP 工具）。 */
    private fun hasMatchingExposedTool(normalized: String, tools: List<ToolDefinition>): Boolean {
        val names = tools.mapTo(mutableSetOf()) { it.name }
        if (names.any { it.startsWith("mcp_") }) return true
        return TOOL_FAMILIES
            .filter { family -> family.keywords.any { normalized.contains(it) } }
            .any { family -> family.toolNames.any { it in names } }
    }

    /**
     * v2.0: 判断用户是否明确要求执行动作(工具意图)。
     *
     * 与 [isSimpleToolRequest] 不同:后者只描述"短句",用于工具收窄;
     * 本函数供"是否压缩本轮思考/截断 maxTokens"判断,必须只在用户真正要动手时返回 true。
     * 否则用户开着深度思考发一句"你好",思考会被误当成"工具轮的重复推理"而吞掉。
     */
    fun isDirectToolRequest(userText: String, tools: List<ToolDefinition> = emptyList()): Boolean {
        val normalized = userText.trim().lowercase()
        if (normalized.isBlank()) return false
        if (normalized.containsAny(EXPLICIT_TOOL_KEYWORDS)) return true
        val hasMcpTools = tools.any { it.name.startsWith("mcp_") }
        return hasMcpTools &&
            !normalized.containsAny(QUESTION_KEYWORDS) &&
            normalized.containsAny(MCP_ACTION_KEYWORDS)
    }

    /**
     * 默认分层收窄(v2.x 工具瘦身阶段1,升级自 v2.0 简单请求收窄)。
     *
     * 工具面大于 [SIMPLE_TOOL_SUBSET_THRESHOLD] 时,按 [ToolCategories] 分层:
     *  - CORE / STANDARD:恒发(模型能力底座与常开稳定工具);
     *  - OPTIONAL:命中关键词族、本会话用过(粘性)、会话内已授权,或明确动作请求(宽松兜底)才发;
     *  - GLOBAL:命中关键词族、本会话用过、会话内已授权才发(未授权/未命中不发);
     *  - 未登记分类的工具(MCP / 插件 / 技能等)保持原可见性。
     *
     * 小工具面(≤阈值)完全不动 — 助手显式配置的小清单优先语义保留。
     * 纯关键词规则、无副作用,避免向量检索可能带来的不确定误召回。
     *
     * @param stickyToolNames 本会话历史中已调用过的工具名(用过的工具后续轮次持续可见)
     * @param authorizedToolNames 本会话内用户点过"本会话允许"的工具名集合
     * @param loadedToolNames find_tools 动态装载的工具名(命中后持续可见)
     * @param skillToolNames 本轮工具面里的技能名集合(技能未登记 ToolCategories 分类,
     *        与 OPTIONAL 同口径收窄:需命中/装载/粘性/授权才发;MCP/插件等其它
     *        未登记分类的动态工具仍保持既有可见性)
     */
    @Suppress("LongParameterList")
    fun filterToolsForRequest(
        userText: String,
        tools: List<ToolDefinition>,
        stickyToolNames: Set<String> = emptySet(),
        authorizedToolNames: Set<String> = emptySet(),
        loadedToolNames: Set<String> = emptySet(),
        skillToolNames: Set<String> = emptySet(),
        alwaysIncludeToolNames: Set<String> = emptySet(),
    ): List<ToolDefinition> {
        return if (tools.size <= SIMPLE_TOOL_SUBSET_THRESHOLD) {
            tools
        } else {
            val normalized = userText.trim().lowercase()
            if (normalized.isBlank()) {
                tools
            } else {
                val matched = TOOL_FAMILIES.filter { family -> family.keywords.any { normalized.contains(it) } }
                val familyAllowed = matched.flatMapTo(mutableSetOf()) { it.toolNames }
                val dynamicAllowed = familyAllowed + stickyToolNames + authorizedToolNames + loadedToolNames + alwaysIncludeToolNames
                tools.filter { tool ->
                    if (tool.name in alwaysIncludeToolNames) return@filter true
                    when (ToolCategories.categoryOf(tool.name)) {
                        // 未登记分类(MCP / 插件 / 技能等动态工具):
                        //  - 技能:与 OPTIONAL 同口径收窄,按家族命中/粘性/动态装载按需放行;
                        //  - 其余(MCP / 插件)保持既有可见性。
                        null ->
                            tool.name in ALWAYS_VISIBLE_SKILL_NAMES ||
                                tool.name !in skillToolNames ||
                                tool.name in dynamicAllowed
                        ToolCategory.CORE, ToolCategory.STANDARD, ToolCategory.LEGACY -> true
                        ToolCategory.OPTIONAL, ToolCategory.GLOBAL -> tool.name in dynamicAllowed
                    }
                }
            }
        }
    }

    /** 工具族:关键词 → 相关工具集合。 */
    private data class ToolFamily(val keywords: Set<String>, val toolNames: Set<String>)

    private val ALWAYS_VISIBLE_SKILL_NAMES = setOf("knowledge_search")

    private const val SIMPLE_TOOL_SUBSET_THRESHOLD = 20

    private val TOOL_FAMILIES =
        listOf(
            ToolFamily(
                keywords = setOf("搜索", "搜一下", "查一下", "查资料", "联网", "最新", "新闻", "http", "接口", "api", "search", "latest news"),
                toolNames = setOf("web_search", "web_fetch", "parse_link", "http_get", "http_post"),
            ),
            ToolFamily(
                keywords = setOf("论文", "arxiv", "学术", "paper", "research paper"),
                toolNames = setOf("arxiv_search"),
            ),
            ToolFamily(
                keywords = setOf("天气", "气温", "下雨", "weather", "forecast"),
                toolNames = setOf("get_weather"),
            ),
            ToolFamily(
                keywords = setOf("闹钟", "提醒", "倒计时", "日历", "日程", "reminder", "alarm", "timer", "calendar", "定位", "位置", "where"),
                toolNames =
                setOf(
                    "set_alarm",
                    "get_location",
                    "set_timer",
                    "add_calendar_event",
                    "update_calendar_event",
                    "delete_calendar_event",
                    "calendar_today",
                    "schedule_reminder",
                    "cancel_reminder",
                    "list_reminders",
                ),
            ),
            ToolFamily(
                keywords = setOf("定时任务", "计划任务", "定期", "周期", "每天", "每周", "scheduled task", "schedule"),
                toolNames =
                setOf(
                    "scheduled_task_create",
                    "scheduled_task_list",
                    "scheduled_task_update",
                    "scheduled_task_delete",
                    "scheduled_task_execute",
                    "scheduled_task_get_history",
                ),
            ),
            ToolFamily(
                keywords = setOf("计划", "步骤", "拆解", "规划", "plan", "task plan"),
                toolNames = setOf("task_plan", "update_plan_step"),
            ),
            ToolFamily(
                keywords = setOf("电量", "电池", "充电", "battery"),
                toolNames = setOf("get_battery_info", "screen_time"),
            ),
            ToolFamily(
                keywords = setOf(
                    "内存", "存储", "屏幕参数", "分辨率", "cpu", "处理器", "传感器",
                    "设备信息", "手机型号", "设备", "device", "memory", "storage",
                ),
                toolNames =
                setOf(
                    "get_device_info",
                    "get_storage_info",
                    "get_memory_info",
                    "get_display_info",
                    "get_cpu_info",
                    "get_sensors_list",
                    "get_network_info",
                ),
            ),
            ToolFamily(
                keywords = setOf(
                    "自检", "运行时", "平台能力", "沙盒", "工具能不能用", "权限状态", "通道状态",
                    "runtime", "selfcheck", "platform", "permission",
                ),
                toolNames = setOf(
                    "runtime_selfcheck",
                    "platform_selfcheck",
                    "screen_permission_status",
                    "screen_open_settings",
                    "tool_status",
                ),
            ),
            ToolFamily(
                keywords = setOf("蓝牙", "wifi", "无线网", "网络状态", "bluetooth"),
                toolNames = setOf("get_wifi_info", "get_bluetooth_devices", "toggle_wifi", "toggle_bluetooth"),
            ),
            ToolFamily(
                keywords = setOf("手电筒", "闪光灯", "亮度", "音量", "震动", "静音", "brightness", "volume", "flashlight", "vibrate"),
                toolNames =
                setOf(
                    "toggle_flashlight",
                    "set_brightness",
                    "get_brightness",
                    "set_volume",
                    "get_volume",
                    "vibrate",
                ),
            ),
            ToolFamily(
                keywords = setOf(
                    "应用", "打开", "打开应用", "启动应用", "装了哪些应用", "安装的应用", "应用列表",
                    "最近通知", "通知栏", "系统设置", "应用设置", "app", "open app", "launch app", "installed apps",
                ),
                toolNames =
                setOf(
                    "app_list",
                    "app_launch",
                    "app_settings",
                    "open_app",
                    "list_installed_apps",
                    "get_recent_notifications",
                    "open_system_setting",
                ),
            ),
            ToolFamily(
                keywords = setOf("应用", "卸载", "强行停止", "强制停止", "清除数据", "清缓存", "app", "uninstall", "force stop", "clear data"),
                toolNames = setOf("app_force_stop", "app_clear_data", "app_uninstall"),
            ),
            ToolFamily(
                keywords = setOf("发短信", "发邮件", "打电话", "拨号", "send sms", "send email", "make a call"),
                toolNames = setOf("send_sms", "send_email", "make_phone_call"),
            ),
            ToolFamily(
                keywords = setOf("导航", "地图", "去哪", "路线", "maps", "navigate to"),
                toolNames = setOf("open_maps"),
            ),
            ToolFamily(
                keywords = setOf("联系人", "通讯录", "名片", "contact"),
                toolNames = setOf("add_contact", "get_contacts_list", "get_contacts_count"),
            ),
            ToolFamily(
                keywords = setOf("打开网址", "打开链接", "open url", "分享", "share"),
                toolNames = setOf("open_url", "share_text"),
            ),
            ToolFamily(
                keywords = setOf("剪贴板", "复制", "粘贴", "clipboard", "前台应用", "foreground"),
                toolNames = setOf("clipboard_read", "clipboard_write", "get_foreground_app"),
            ),
            ToolFamily(
                keywords = setOf(
                    "记忆", "记住", "记住这个", "回忆", "经验", "memory", "忘掉", "忘记", "forget",
                    "置顶", "取消置顶", "删除记忆", "pin", "unpin",
                    // v2.6.7 fix (AUDIT F4): 用户提长期要求（“以后别…”）应能带出偏好沉淀工具。
                    "以后", "别再", "不要再", "习惯", "偏好", "preference",
                ),
                toolNames =
                setOf(
                    "pin_memory",
                    "unpin_memory",
                    "recall_experience",
                    "record_experience",
                    "search_memory",
                    "search_conversation",
                    "save_memory",
                    "delete_memory",
                    "remember_preference",
                ),
            ),
            ToolFamily(
                keywords = setOf("记忆配置", "记忆设置", "memory config"),
                toolNames = setOf("memory_config_get", "memory_config_set"),
            ),
            ToolFamily(
                keywords = setOf("随记", "灵感", "想法", "牵挂", "thought"),
                toolNames = setOf("note_thought", "proactive_message_wish"),
            ),
            ToolFamily(
                // v2.6.2（用户反馈）: 助手翻看其他会话 —— session_* 工具族
                keywords = setOf(
                    "会话", "对话记录", "聊天记录", "历史会话", "另一个对话", "别的对话",
                    "翻看", "翻一下", "之前聊", "之前说", "我们聊过", "session",
                ),
                toolNames =
                setOf(
                    "session_list",
                    "session_read",
                    "session_rename",
                    "session_move_folder",
                    "session_archive",
                    "session_delete",
                ),
            ),
            ToolFamily(
                keywords = setOf("笔记", "速记", "记一下", "note", "note down"),
                toolNames =
                setOf(
                    "quick_note_add",
                    "quick_note_list",
                    "quick_note_get",
                    "quick_note_update",
                    "quick_note_delete",
                    "quick_note_pin",
                ),
            ),
            ToolFamily(
                keywords = setOf("知识库", "文档库", "资料库", "手册", "knowledge", "knowledge base", "kb"),
                toolNames =
                setOf(
                    "knowledge_search",
                    "knowledge_list_docs",
                    "knowledge_read_doc",
                    "knowledge_create_kb",
                    "knowledge_delete_doc",
                    "knowledge_delete_kb",
                ),
            ),
            ToolFamily(
                keywords = setOf("资源", "资源库", "资料库", "存个资源", "resource"),
                toolNames =
                setOf(
                    "resource_add",
                    "resource_list",
                    "resource_search",
                    "resource_get",
                    "resource_delete",
                ),
            ),
            ToolFamily(
                keywords = setOf("测试", "echo", "回显", "test tool"),
                toolNames = setOf("echo"),
            ),
            ToolFamily(
                keywords = setOf(
                    "打开诊断", "运行诊断", "打开模型设置", "打开助手设置", "打开定时任务", "打开任务详情",
                    "打开产物", "查看产物", "open diagnostics", "model settings", "agent settings",
                    "open scheduled tasks", "open task", "open artifact", "view artifact",
                ),
                toolNames = setOf(NativeChatDestination.TOOL_NAME),
            ),
            ToolFamily(
                keywords = setOf(
                    "对比", "比较", "清单", "勾选", "compare", "comparison", "checklist", "check list",
                    "比較", "チェックリスト", "비교", "체크리스트", "comparar", "comparación", "lista de verificación",
                    "comparação", "lista de tarefas", "сравн", "чек-лист",
                ),
                toolNames = setOf("show_card", "update_card_data"),
            ),
            ToolFamily(
                keywords = setOf("通知", "卡片", "进度", "todo", "提醒我", "喊我", "渲染", "图表", "数据可视化", "可视化", "render", "chart"),
                toolNames =
                setOf(
                    "notify",
                    "show_card",
                    "update_card_data",
                    "todo_write",
                    "current_status",
                    "render_data",
                    "proactive_message_wish",
                ),
            ),
            ToolFamily(
                // v2.x: token 用量自查 —— 用户问「花了多少 / 上下文还剩多少」时才需要它
                keywords = setOf(
                    "token", "用量", "消耗", "花了多少", "用了多少", "上下文", "占用", "余额", "成本", "usage",
                ),
                toolNames = setOf("get_token_usage"),
            ),
            ToolFamily(
                keywords = setOf("编码", "解码", "base64", "哈希", "uuid", "密码", "翻译", "translate", "encode", "decode", "hash"),
                toolNames =
                setOf(
                    "url_encode", "url_decode", "base64_encode", "base64_decode", "hash_text",
                    "generate_uuid", "random_number", "json_pretty", "generate_password", "translate",
                ),
            ),
            ToolFamily(
                // 关键词覆盖语音/朗读/画图/视频/二维码，命中即装载
                keywords = setOf(
                    "画图", "画", "图片", "生成图", "视频", "二维码", "朗读", "图像",
                    "语音", "发语音", "念一下", "说给我听", "语音消息",
                    "image", "video", "qr code", "voice", "tts",
                ),
                toolNames = setOf("generate_image", "generate_video", "generate_qr_code", "speak_text", "send_voice", "list_cloned_voices"),
            ),
            ToolFamily(
                keywords = setOf("子代理", "后台", "并行", "多步", "深度研究", "委托", "助手", "协作", "转交", "subagent", "delegate"),
                toolNames = setOf("subagent_task", "subagent_run", "subagent_close", "delegate_agent"),
            ),
            ToolFamily(
                keywords = setOf("助手管理", "创建助手", "人设", "删除助手", "助手列表", "assistant"),
                toolNames = setOf(
                    "assistant_manage_list",
                    "assistant_manage_create",
                    "assistant_manage_update_persona",
                    "assistant_manage_delete",
                ),
            ),
            ToolFamily(
                keywords = setOf("群聊", "渠道", "表情包", "私聊", "channel", "sticker"),
                toolNames =
                setOf(
                    "channel_pass", "channel_read_context", "channel_reply", "agent_phone",
                    "list_stickers", "send_sticker",
                    "send_channel_message", "relay_channel_message", "channel_list",
                ),
            ),
            ToolFamily(
                keywords = setOf("文件", "文档", "目录", "公共目录", "pdf", "链接", "下载", "file", "document", "download"),
                // v2.6.7 fix (AUDIT F4): read_user_file 是“读用户设备上的文件”的入口，
                // 不补进本族时，说“读一下这个文件”带不出它。
                toolNames =
                setOf(
                    "read_file",
                    "write_file",
                    "list_dir",
                    "delete_file",
                    "file_exists",
                    "read_user_file",
                    "read_public_file",
                    "list_public_files",
                    "create_download",
                    "parse_pdf",
                    "parse_link",
                    "file_download",
                    "save_to_downloads",
                ),
            ),
            ToolFamily(
                keywords = setOf("ping", "dns", "公网 ip", "public ip"),
                toolNames = setOf("ping_host", "dns_lookup", "get_public_ip"),
            ),
            ToolFamily(
                keywords = setOf("工作区", "挂载", "项目", "工程", "代码", "仓库", "脚本", "搜索代码", "文件", "workspace", "grep", "mount"),
                toolNames =
                setOf(
                    "workspace_list",
                    "workspace_read",
                    "workspace_write",
                    WorkspaceDocumentTool.NAME,
                    "workspace_edit",
                    "workspace_delete",
                    "workspace_mkdir",
                    "workspace_move",
                    "workspace_copy",
                    "workspace_grep",
                    "workspace_mounts",
                ),
            ),
            ToolFamily(
                keywords = setOf("生成文档", "图表", "条形图", "pdf", "docx", "xlsx", "spreadsheet", "chart"),
                toolNames = setOf(WorkspaceDocumentTool.NAME),
            ),
            ToolFamily(
                keywords = setOf("浏览器", "网页", "打开网站", "网址", "browser", "webpage"),
                toolNames =
                setOf(
                    "browser_navigate",
                    "browser_click",
                    "browser_type",
                    "browser_extract",
                    "browser_scroll_bottom",
                    "browser_get_html",
                    "browser_snapshot",
                    "browser_screenshot",
                ),
            ),
            ToolFamily(
                keywords = setOf("mcp", "插件服务", "服务器", "mcp server"),
                toolNames =
                setOf(
                    "mcp_mgmt_list",
                    "mcp_mgmt_configure",
                    "mcp_mgmt_remove",
                    "mcp_mgmt_bind_assistant",
                    "mcp_mgmt_reconnect",
                ),
            ),
            ToolFamily(
                keywords = setOf("技能", "插件", "skill", "plugin"),
                toolNames =
                setOf(
                    "plugin_market_search",
                    "plugin_market_install",
                    "plugin_market_uninstall",
                    "plugin_market_set_enabled",
                    "install_skill",
                    "author_plugin",
                    "list_skills",
                    "enable_skill",
                    "disable_skill",
                    "update_skill",
                    "uninstall_skill",
                    "skill_resource",
                    "skill_manage_list",
                    "skill_manage_toggle",
                    "skill_manage_delete",
                ),
            ),
            ToolFamily(
                keywords = setOf("终端", "命令行", "后台命令", "进程", "终端任务", "shell", "adb", "termux", "系统命令", "执行命令"),
                toolNames =
                setOf(
                    "device_shell",
                    "terminal_exec",
                    "terminal_job_start",
                    "terminal_job_status",
                    "terminal_job_kill",
                    "terminal_job_list",
                    "termux_exec",
                ),
            ),
            ToolFamily(
                // v2.6.1（用户反馈）: Python 请求此前不命中任何族。内置 Python 工具属 GLOBAL 分类，
                // 未命中即不随请求发送，模型只看得到 terminal_exec / execute_shell，于是去 shell 里
                // 寻找 python 解释器（内嵌运行时没有该命令、bin 为空），反复空转。
                keywords =
                setOf(
                    "脚本",
                    "代码",
                    "javascript",
                    "node",
                    "js 脚本",
                    "执行代码",
                    "script",
                    "python",
                    "python3",
                    "python 脚本",
                    "python脚本",
                ),
                toolNames =
                setOf(
                    "execute_javascript",
                    "execute_node_script",
                    "execute_python_script",
                    "execute_shell",
                ),
            ),
            ToolFamily(
                keywords = setOf("系统设置", "settings", "日志", "logcat", "安装列表", "root 操作", "网络开关", "输入注入"),
                toolNames =
                setOf(
                    "settings_get",
                    "settings_put",
                    "am_start",
                    "list_packages",
                    "logcat_tail",
                    "input_inject",
                    "network_toggle",
                ),
            ),
            ToolFamily(
                keywords = setOf("本机无线调试", "无线 adb", "本机 adb", "on-device wireless debugging", "local adb"),
                toolNames = setOf("screen_muse_local_debug"),
            ),
            ToolFamily(
                // 仅暴露规范的 screen_* 族，不再并行暴露已弃用的重复 ui_* 工具
                keywords = setOf("屏幕", "界面", "当前应用", "前台应用", "读屏", "屏幕上", "screen content", "what's on screen"),
                toolNames =
                setOf(
                    "screen_read",
                    "screen_current_app",
                    "screen_permission_status",
                    "screen_open_settings",
                ),
            ),
            ToolFamily(
                // 仅暴露规范的 screen_* 操作工具，避免与废弃 ui_* 重复混淆
                keywords =
                setOf(
                    "自动点击", "点击屏幕", "点击按钮", "帮我点", "滑动屏幕",
                    "界面操作", "屏幕操作", "输入文字", "按键", "无障碍",
                    "auto click", "tap", "swipe", "accessibility",
                ),
                toolNames =
                setOf(
                    "screen_back", "screen_home", "screen_tap", "screen_tap_text", "screen_swipe",
                    "screen_input", "screen_open_notifications", "screen_wait", "screen_pinch",
                    "screen_swipe_path", "screen_open_settings",
                ),
            ),
            ToolFamily(
                keywords = setOf(
                    "自动操作", "自动化", "自动执行", "自动打开", "虚拟屏", "多步操作",
                    "打开微信", "发微信", "去美团", "点外卖", "在淘宝", "去淘宝", "刷小红书",
                    "操作手机", "手机上打开", "帮我在", "agent 操作",
                    "virtual screen", "automation workflow", "automate",
                ),
                toolNames = setOf("automation_workflow", "ui_agent", "virtual_screen", "virtual_screen_input", "screen_read", "app_launch"),
            ),
            ToolFamily(
                keywords = setOf("连接器", "oauth", "connector"),
                toolNames = setOf("connector_list", "call_connector"),
            ),
        )

    private fun String.containsAny(values: Set<String>): Boolean = values.any { contains(it) }

    private const val SIMPLE_REQUEST_MAX_CHARS = 120

    private val COMPLEXITY_KEYWORDS =
        setOf(
            "为什么",
            "分析",
            "比较",
            "方案",
            "设计",
            "解释",
            "详细",
            "规划",
            "how",
            "why",
            "analyze",
            "compare",
            "design",
            "explain",
        )
    private val NO_TOOL_KEYWORDS =
        setOf(
            "不要调用任何工具", "不要调用工具", "不要使用任何工具", "不要使用工具",
            "禁止调用工具", "禁止使用工具", "只列清单不要调用", "只列出清单不要调用",
            "仅列清单", "仅列出清单", "不要执行工具", "不要执行任何工具",
            "do not call any tools", "don't call any tools", "do not use tools", "without using tools",
            "no tool calls", "no tools",
        )

    /** 判断用户输入是否明确表达网页联网检索意图（用于 Gemini AUTO 模式判定是否切换为原生搜索）。 */
    fun shouldPreferNativeWebSearch(userText: String): Boolean {
        val normalized = userText.trim().lowercase()
        if (normalized.isBlank() || shouldDisableTools(normalized)) return false
        return NATIVE_WEB_SEARCH_KEYWORDS.any { normalized.contains(it) }
    }

    private val NATIVE_WEB_SEARCH_KEYWORDS =
        setOf(
            "搜索",
            "搜一下",
            "查一下",
            "查资料",
            "联网",
            "最新",
            "新闻",
            "网页",
            "官网",
            "百科",
            "search",
            "web",
            "news",
            "latest",
            "google",
        )

    private val EXPLICIT_TOOL_KEYWORDS =
        setOf(
            "调用",
            "使用工具",
            "执行",
            "搜索",
            "查资料",
            "查一下",
            "联网",
            "保存到记忆",
            "设闹钟",
            "设置提醒",
            "倒计时",
            "发短信",
            "发邮件",
            "打开应用",
            "画图",
            "生成图片",
            "回显",
            "echo",
            "calculator",
            "calculate",
            "current time",
            "what time",
        )
    private val QUESTION_KEYWORDS = setOf("怎么", "如何", "什么是", "能不能", "是否", "为什么", "how", "what", "why")
    private val MCP_ACTION_KEYWORDS =
        setOf(
            "创建", "新建", "新增", "添加", "建立", "建一个", "查询", "查一下", "查找", "读取", "读一下",
            "列出", "获取", "更新", "修改", "编辑", "删除", "提交", "同步", "发送", "发布", "写入",
            "create", "list", "get", "read", "update", "delete", "send", "open", "add", "edit", "publish", "sync",
        )
}
