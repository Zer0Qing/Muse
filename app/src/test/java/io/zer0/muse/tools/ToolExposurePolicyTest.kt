package io.zer0.muse.tools

import io.zer0.ai.core.ToolDefinition
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolExposurePolicyTest {

    private fun tool(name: String) = ToolDefinition(
        name = name,
        description = name,
        parametersJsonSchema = """{"type":"object","properties":{}}""",
    )

    private val allTools = listOf(
        tool("calculator"),
        tool("echo"),
        tool("get_current_time"),
        tool("web_search"),
        tool("web_fetch"),
        tool("send_sms"),
        tool("delegate_agent"),
        tool("generate_image"),
    )

    @Test
    fun `simple tool request can disable repeated reasoning`() {
        assertTrue(ToolExposurePolicy.isSimpleToolRequest("帮我算一下 1+2"))
        assertTrue(ToolExposurePolicy.isSimpleToolRequest("调用 echo 记录一下"))
        assertFalse(ToolExposurePolicy.isSimpleToolRequest("请分析这个方案为什么失败"))
    }

    @Test
    fun `explicit no-tool request disables provider tool calls`() {
        assertTrue(ToolExposurePolicy.shouldDisableTools("列出所有工具，不要调用任何工具"))
        assertTrue(ToolExposurePolicy.shouldDisableTools("list all tools, do not call any tools"))
        assertFalse(ToolExposurePolicy.shouldRequireTool("列出所有工具，不要调用任何工具", allTools))
    }

    @Test
    fun `explicit action requires tool choice`() {
        assertTrue(
            ToolExposurePolicy.shouldRequireTool(
                "帮我搜索一下今天的新闻",
                allTools,
            ),
        )
        assertTrue(
            ToolExposurePolicy.shouldRequireTool(
                "echo hello",
                allTools,
            ),
        )
        assertFalse(
            ToolExposurePolicy.shouldRequireTool(
                "今天心情不错",
                allTools,
            ),
        )
    }

    @Test
    fun `MCP action can require a tool without explicitly saying MCP`() {
        assertTrue(
            ToolExposurePolicy.shouldRequireTool(
                "帮我创建一个 issue",
                allTools + tool("mcp_github__create_issue"),
            ),
        )
        assertTrue(
            ToolExposurePolicy.shouldRequireTool(
                "帮我查找这个 issue",
                allTools + tool("mcp_github__search_issues"),
            ),
        )
    }

    /** 构造一个"工具很多"的列表,覆盖收窄逻辑的触发阈值。 */
    private val manyTools = allTools + listOf(
        tool("set_alarm"), tool("toggle_flashlight"), tool("quick_note_add"), tool("translate"),
        tool("get_weather"), tool("open_app"), tool("clipboard_read"), tool("search_memory"),
        tool("generate_video"), tool("parse_pdf"), tool("ping_host"), tool("notify"),
        tool("show_card"), tool("todo_write"), tool("share_text"), tool("set_timer"),
        tool("list_reminders"), tool("base64_encode"), tool("mcp_github__create_issue"), tool("mcp_files__list"),
        tool("workspace_write"), tool("browser_navigate"), tool("plugin_market_install"),
        tool("session_list"), tool("session_read"), tool("session_delete"),
    )

    @Test
    fun `comparison and checklist intent keep card tools visible without forcing a call`() {
        val tools = manyTools + tool("update_card_data")
        for (prompt in listOf("帮我对比这三个方案", "给我一份出发前的勾选清单", "Compare these plans", "Make a trip checklist")) {
            val exposed = ToolExposurePolicy.filterToolsForRequest(prompt, tools)
            assertTrue(exposed.any { it.name == "show_card" })
            assertTrue(exposed.any { it.name == "update_card_data" })
            assertFalse(ToolExposurePolicy.shouldRequireTool(prompt, exposed.filterNot { it.name.startsWith("mcp_") }))
        }
    }

    @Test
    fun `session keywords expose the session family`() {
        // v2.6.2（用户反馈）: 助手翻看其他会话 —— “会话”类关键词应带出 session_read。
        val filtered = ToolExposurePolicy.filterToolsForRequest("帮我看看之前的会话都聊了什么", manyTools)
        val names = filtered.map { it.name }.toSet()
        assertTrue("session_read 应随会话族暴露", "session_read" in names)
        assertTrue("session_list 应随会话族暴露", "session_list" in names)
        assertFalse("无关可选工具应被收窄", "generate_video" in names)
    }

    @Test
    fun `require tool needs a matching exposed tool`() {
        // v2.6.2（工具审计）: 命中关键词但没有匹配工具时不强发 required。
        assertTrue("有匹配工具时应要求工具", ToolExposurePolicy.shouldRequireTool("帮我搜索一下今天的新闻", listOf(tool("web_search"))))
        assertFalse("无匹配工具时不应强发 required", ToolExposurePolicy.shouldRequireTool("帮我搜索一下今天的新闻", listOf(tool("calculator"))))
    }

    @Test
    fun `simple matched request keeps only family core standard and mcp`() {
        val filtered = ToolExposurePolicy.filterToolsForRequest("设个明天早上八点的闹钟", manyTools)
        val names = filtered.map { it.name }.toSet()
        assertTrue("命中族工具应保留", "set_alarm" in names)
        assertTrue("核心工具应保留", "calculator" in names)
        assertTrue("常开工具应保留", "web_search" in names)
        assertTrue("MCP 工具应保留", "mcp_github__create_issue" in names)
        assertFalse("无关可选工具应被收窄", "generate_image" in names)
        assertFalse("无关全局工具应被收窄", "workspace_write" in names)
    }

    @Test
    fun `unmatched simple request narrows to core and standard`() {
        val filtered = ToolExposurePolicy.filterToolsForRequest("你好呀,今天心情不错", manyTools)
        val names = filtered.map { it.name }.toSet()
        assertTrue("常开工具应保留", "web_search" in names)
        assertFalse("无关可选工具应被收窄", "echo" in names)
        assertFalse("无关全局工具应被收窄", "browser_navigate" in names)
    }

    @Test
    fun `complex request without action keywords also narrows`() {
        val filtered = ToolExposurePolicy.filterToolsForRequest("请分析这个方案为什么失败", manyTools)
        assertTrue(filtered.size < manyTools.size)
        assertFalse(filtered.map { it.name }.contains("echo"))
    }

    @Test
    fun `complex direct request keeps optional and global narrowed unless matched`() {
        val filtered = ToolExposurePolicy.filterToolsForRequest(
            "帮我执行一下：分析这份数据,然后整理成笔记发给团队",
            manyTools,
        )
        val names = filtered.map { it.name }.toSet()
        assertFalse("无关可选工具不应全量放开", "echo" in names)
        assertFalse("全局工具仍需命中或授权", "workspace_write" in names)
    }

    @Test
    fun `global tools need family hit sticky or authorization`() {
        val hit = ToolExposurePolicy.filterToolsForRequest("帮我改一下工作区里的代码", manyTools)
        assertTrue("族命中应放开工作区工具", "workspace_write" in hit.map { it.name })
        val sticky = ToolExposurePolicy.filterToolsForRequest(
            "继续",
            manyTools,
            stickyToolNames = setOf("browser_navigate"),
        )
        assertTrue("会话粘性应保留用过的工具", "browser_navigate" in sticky.map { it.name })
        val authorized = ToolExposurePolicy.filterToolsForRequest(
            "继续",
            manyTools,
            authorizedToolNames = setOf("plugin_market_install"),
        )
        assertTrue("会话授权应保留工具", "plugin_market_install" in authorized.map { it.name })
        val loaded = ToolExposurePolicy.filterToolsForRequest(
            "继续",
            manyTools,
            loadedToolNames = setOf("workspace_write"),
        )
        assertTrue("find_tools 装载的工具应持续可见", "workspace_write" in loaded.map { it.name })
    }

    @Test
    fun `small tool face is untouched by tiering`() {
        val small = allTools.take(8)
        val filtered = ToolExposurePolicy.filterToolsForRequest("你好", small)
        assertTrue(filtered.size == small.size)
    }

    @Test
    fun `greeting is not a direct tool request`() {
        // v2.0 回归:短句问候不应被当成工具意图,否则深度思考会被误降级而看不到思考过程
        assertFalse(ToolExposurePolicy.isDirectToolRequest("你好"))
        assertFalse(ToolExposurePolicy.isDirectToolRequest("你好", allTools))
        assertFalse(ToolExposurePolicy.isDirectToolRequest("今天心情不错", allTools))
    }

    @Test
    fun `explicit action is a direct tool request`() {
        assertTrue(ToolExposurePolicy.isDirectToolRequest("帮我搜索一下今天的新闻", allTools))
        assertTrue(ToolExposurePolicy.isDirectToolRequest("帮我设置提醒：明天早上八点叫我", allTools))
        assertTrue(
            ToolExposurePolicy.isDirectToolRequest(
                "帮我创建一个 issue",
                allTools + tool("mcp_github__create_issue"),
            ),
        )
        // 问句式 MCP 操作词不算动作请求
        assertFalse(
            ToolExposurePolicy.isDirectToolRequest(
                "什么是 MCP",
                allTools + tool("mcp_github__create_issue"),
            ),
        )
    }

    @Test
    fun `python request exposes the builtin python script tool`() {
        // v2.6.1 回归: 内置 Python 工具属 GLOBAL 分类,需命中关键词族才发声。
        // 此前脚本族只列了 js/node,未含 python → 用户说"用 python 跑"时工具根本不发出去,
        // 模型只能去 shell 找解释器(用户实测反复空转)。
        val scriptTools = padding + listOf(
            tool("execute_javascript"), tool("execute_node_script"),
            tool("execute_python_script"), tool("execute_shell"),
            tool("calculator"),
        )
        val zhAsks = ToolExposurePolicy.filterToolsForRequest("帮我用 python 跑个脚本处理数据", scriptTools)
            .map { it.name }.toSet()
        assertTrue("中文 python 请求应带出内置 Python 工具", "execute_python_script" in zhAsks)
        assertTrue("同时保留 Node 工具", "execute_node_script" in zhAsks)

        val enAsks = ToolExposurePolicy.filterToolsForRequest("run a python3 script to parse this csv", scriptTools)
            .map { it.name }.toSet()
        assertTrue("英文 python3 请求应带出内置 Python 工具", "execute_python_script" in enAsks)
    }

    @Test
    fun `unrelated chat still narrows the python tool`() {
        // 反向回归: python 族不应扩大命中面,闲聊时照旧收窄。
        val scriptTools = padding + listOf(
            tool("execute_python_script"), tool("execute_node_script"), tool("calculator"),
        )
        val idle = ToolExposurePolicy.filterToolsForRequest("你好呀,今天心情不错", scriptTools)
            .map { it.name }.toSet()
        assertFalse("闲聊不应带出 Python 工具", "execute_python_script" in idle)
    }

    @Test
    fun `skill tools are narrowed by default and released when matched or loaded`() {
        // 回归(工具瘦身阶段4):技能在 ToolCategories 里无分类,未收窄前会随请求全量发出,
        // 是工具 schema 占位的最大来源。现与 OPTIONAL 同口径收窄。
        val withSkills = manyTools + listOf(
            tool("skill_weekly_report"),
            tool("skill_translate_doc"),
        )
        val skillNames = setOf("skill_weekly_report", "skill_translate_doc")

        // 无关闲聊:技能应被收窄。
        val idle = ToolExposurePolicy.filterToolsForRequest(
            "你好呀",
            withSkills,
            skillToolNames = skillNames,
        ).map { it.name }.toSet()
        assertFalse("无关技能应被收窄", "skill_weekly_report" in idle)
        assertFalse("无关技能应被收窄", "skill_translate_doc" in idle)

        // find_tools 装载后:技能应持续可见。
        val loaded = ToolExposurePolicy.filterToolsForRequest(
            "继续",
            withSkills,
            loadedToolNames = setOf("skill_weekly_report"),
            skillToolNames = skillNames,
        ).map { it.name }.toSet()
        assertTrue("已装载技能应可见", "skill_weekly_report" in loaded)
        assertFalse("未装载技能仍应收窄", "skill_translate_doc" in loaded)

        // 未传 skillToolNames(旧行为)时,未登记分类仍按既有可见性。
        val legacy = ToolExposurePolicy.filterToolsForRequest(
            "你好呀",
            withSkills,
        ).map { it.name }.toSet()
        assertTrue("未声明为技能时保持既有可见性", "skill_weekly_report" in legacy)
    }

    @Test
    fun `工作区族命中时能带出 workspace_edit`() {
        // 工具存在但发不出去等于不存在：工作区族的 toolNames 必须含 workspace_edit，
        // 否则用户说“改一下工作区里的代码”时这个工具不会被露出，find_tools 也无从谈起。
        val workspaceTools = padding + listOf(
            tool("workspace_read"), tool("workspace_write"), tool("workspace_edit"), tool("calculator"),
        )

        val hit = ToolExposurePolicy.filterToolsForRequest("帮我改一下工作区里的代码", workspaceTools)
            .map { it.name }
            .toSet()
        assertTrue("工作区族命中应带出 workspace_edit", "workspace_edit" in hit)
        assertTrue("同族其他工具行为不变", "workspace_write" in hit)
    }

    /** 填充到收窄阈值(20)以上，否则分层逻辑不生效。 */
    private val padding = (1..22).map { tool("pad_tool_$it") }

    @Test
    fun `device family narrowing splits cold params from hot toggles`() {
        // 阶段4:设备信息族拆细 — 冷门设备参数按设备关键词命中才发。
        val deviceTools = padding + listOf(
            tool("get_battery_info"), tool("get_memory_info"), tool("get_cpu_info"), tool("get_sensors_list"),
            tool("toggle_flashlight"), tool("vibrate"), tool("toggle_wifi"),
            tool("browser_navigate"), tool("calculator"),
        )
        val batteryOnly = ToolExposurePolicy.filterToolsForRequest("手机还有多少电量", deviceTools)
            .map { it.name }.toSet()
        assertTrue("电量族应带出电池查询", "get_battery_info" in batteryOnly)
        assertFalse("未命中设备参数族时不应发内存查询", "get_memory_info" in batteryOnly)
        assertFalse("未命中设备参数族时不应发传感器查询", "get_sensors_list" in batteryOnly)

        val cpuAsked = ToolExposurePolicy.filterToolsForRequest("帮我看看 CPU 型号", deviceTools)
            .map { it.name }.toSet()
        assertTrue("命中设备参数族应发 CPU 查询", "get_cpu_info" in cpuAsked)
    }

    @Test
    fun `accessibility family splits read from action`() {
        // 阶段4:无障碍族拆细 — 看屏幕 vs 屏幕操作 不再互相带出。
        val autoTools = padding + listOf(
            tool("screen_read"), tool("ui_click"), tool("screen_tap"),
            tool("automation_workflow"), tool("ui_agent"),
            tool("calculator"),
        )
        val looksAtScreen = ToolExposurePolicy.filterToolsForRequest("看看屏幕上是什么", autoTools)
            .map { it.name }.toSet()
        assertTrue("看屏幕应带出读屏", "screen_read" in looksAtScreen)
        assertFalse("看屏幕不应带出点击类", "ui_click" in looksAtScreen)
        assertFalse("看屏幕不应带出 GUI Agent", "ui_agent" in looksAtScreen)
    }

    @Test
    fun `knowledge search list and read tools are always exposed regardless of auto-inject`() {
        val kbTools = padding + listOf(
            tool("knowledge_search"),
            tool("knowledge_list_docs"),
            tool("knowledge_read_doc"),
            tool("calculator"),
        )
        val exposedOnIdle = ToolExposurePolicy.filterToolsForRequest(
            userText = "你好呀",
            tools = kbTools,
            skillToolNames = setOf("knowledge_search"),
        ).map { it.name }.toSet()
        assertTrue("knowledge_search 应始终可见供模型按需检索", "knowledge_search" in exposedOnIdle)
        assertTrue("knowledge_list_docs 应始终可见", "knowledge_list_docs" in exposedOnIdle)
        assertTrue("knowledge_read_doc 应始终可见", "knowledge_read_doc" in exposedOnIdle)
    }

    @Test
    fun `rag auto inject defaults to off so casual chat never pulls KB chunks uninvited`() {
        assertFalse("RAG 自动注入默认应关闭，由模型工具或 @文档名 显式触发", io.zer0.muse.rag.RagConfig().enabled)
    }

    @Test
    fun `demoted optional tools stay hidden on idle chat and expose on family keywords`() {
        val demoted = listOf(
            "subagent_task", "subagent_run", "render_data", "send_voice",
            "delete_memory", "pin_memory", "unpin_memory", "screen_permission_status",
            "runtime_selfcheck", "platform_selfcheck", "get_device_info", "get_battery_info",
            "show_card", "update_card_data", "list_cloned_voices", "clipboard_read",
            "get_foreground_app", "get_network_info", "tool_status", "current_status",
            "notify", "todo_write", "read_user_file", "record_experience", "recall_experience",
        )
        demoted.forEach { name ->
            assertTrue("$name 应归类为 OPTIONAL", ToolCategories.categoryOf(name) == ToolCategory.OPTIONAL)
        }
        val pool = padding + demoted.map { tool(it) } + listOf(tool("calculator"), tool("find_tools"))
        val idle = ToolExposurePolicy.filterToolsForRequest("你好呀", pool).map { it.name }.toSet()
        demoted.forEach { name ->
            assertFalse("闲聊时降级工具 $name 不应常驻暴露", name in idle)
        }
        val clipboardExposed = ToolExposurePolicy.filterToolsForRequest("帮我看看剪贴板内容", pool).map { it.name }.toSet()
        assertTrue("剪贴板关键词应暴露 clipboard_read", "clipboard_read" in clipboardExposed)
        val cardExposed = ToolExposurePolicy.filterToolsForRequest("画一个柱状图卡片", pool).map { it.name }.toSet()
        assertTrue("图表卡片关键词应暴露 show_card", "show_card" in cardExposed)
        assertTrue(ToolExposurePolicy.shouldPreferNativeWebSearch("帮我搜索一下今天的新闻"))
        assertFalse(ToolExposurePolicy.shouldPreferNativeWebSearch("你好呀"))
        assertTrue("find_tools 属 CORE 应恒可见", "find_tools" in idle)

        val voiceHit = ToolExposurePolicy.filterToolsForRequest("把这段话发语音说给我听", pool).map { it.name }.toSet()
        assertTrue("语音关键词应带出 send_voice", "send_voice" in voiceHit)

        val subagentHit = ToolExposurePolicy.filterToolsForRequest("开个子代理帮我并行深度研究", pool).map { it.name }.toSet()
        assertTrue("子代理关键词应带出 subagent_run", "subagent_run" in subagentHit)
        assertTrue("子代理关键词应带出 subagent_task", "subagent_task" in subagentHit)

        val selfcheckHit = ToolExposurePolicy.filterToolsForRequest("做一下运行时自检", pool).map { it.name }.toSet()
        assertTrue("自检关键词应带出 runtime_selfcheck", "runtime_selfcheck" in selfcheckHit)
        assertTrue("自检关键词应带出 platform_selfcheck", "platform_selfcheck" in selfcheckHit)
        assertTrue("自检关键词应带出 screen_permission_status", "screen_permission_status" in selfcheckHit)

        val deviceHit = ToolExposurePolicy.filterToolsForRequest("查一下手机设备信息", pool).map { it.name }.toSet()
        assertTrue("设备关键词应带出 get_device_info", "get_device_info" in deviceHit)

        val memHit = ToolExposurePolicy.filterToolsForRequest("把那条旧记忆置顶或删除记忆", pool).map { it.name }.toSet()
        assertTrue("记忆关键词应带出 pin_memory", "pin_memory" in memHit)
        assertTrue("记忆关键词应带出 unpin_memory", "unpin_memory" in memHit)
        assertTrue("记忆关键词应带出 delete_memory", "delete_memory" in memHit)

        val chartHit = ToolExposurePolicy.filterToolsForRequest("帮我做个图表数据可视化", pool).map { it.name }.toSet()
        assertTrue("图表关键词应带出 render_data", "render_data" in chartHit)
    }

    @Test
    fun `orphan tool families match by clear keywords including delegate and workspace additions`() {
        val pool = padding + listOf(
            tool("mcp_mgmt_list"), tool("workspace_mounts"), tool("workspace_copy"), tool("workspace_grep"),
            tool("arxiv_search"), tool("task_plan"), tool("update_plan_step"),
            tool("install_skill"), tool("author_plugin"), tool("skill_manage_list"),
            tool("note_thought"), tool("app_list"), tool("app_uninstall"),
            tool("terminal_job_start"), tool("terminal_job_list"),
            tool("update_calendar_event"), tool("delete_calendar_event"),
            tool("assistant_manage_create"), tool("memory_config_get"), tool("memory_config_set"),
            tool("delegate_agent"),
        )
        val skillNames = setOf("arxiv_search", "task_plan", "update_plan_step", "install_skill", "author_plugin")

        fun hit(text: String): Set<String> = ToolExposurePolicy.filterToolsForRequest(
            userText = text,
            tools = pool,
            skillToolNames = skillNames,
        ).map { it.name }.toSet()

        assertTrue("mcp 关键词应命中 mcp_mgmt_list", "mcp_mgmt_list" in hit("看看已配置的 mcp 服务器"))
        val ws = hit("查看工作区挂载并搜索代码")
        assertTrue("工作区关键词应命中 workspace_mounts", "workspace_mounts" in ws)
        assertTrue("工作区关键词应命中 workspace_copy", "workspace_copy" in ws)
        assertTrue("工作区关键词应命中 workspace_grep", "workspace_grep" in ws)
        assertTrue("论文关键词应命中 arxiv_search", "arxiv_search" in hit("查一下 arxiv 论文"))
        val plan = hit("拆解一个多步计划")
        assertTrue("计划关键词应命中 task_plan", "task_plan" in plan)
        assertTrue("计划关键词应命中 update_plan_step", "update_plan_step" in plan)
        val sk = hit("帮我编写插件或管理技能")
        assertTrue("技能插件关键词应命中 author_plugin", "author_plugin" in sk)
        assertTrue("技能插件关键词应命中 install_skill", "install_skill" in sk)
        assertTrue("技能插件关键词应命中 skill_manage_list", "skill_manage_list" in sk)
        assertTrue("随记关键词应命中 note_thought", "note_thought" in hit("记一下这条随记灵感"))
        val app = hit("帮我查看并卸载这个应用")
        assertTrue("应用关键词应命中 app_list", "app_list" in app)
        assertTrue("应用卸载关键词应命中 app_uninstall", "app_uninstall" in app)
        val job = hit("查看后台命令进程")
        assertTrue("后台命令关键词应命中 terminal_job_list", "terminal_job_list" in job)
        assertTrue("后台命令关键词应命中 terminal_job_start", "terminal_job_start" in job)
        val cal = hit("修改明天的日历日程")
        assertTrue("日历关键词应命中 update_calendar_event", "update_calendar_event" in cal)
        assertTrue("日历关键词应命中 delete_calendar_event", "delete_calendar_event" in cal)
        assertTrue("助手管理关键词应命中 assistant_manage_create", "assistant_manage_create" in hit("在助手管理里创建助手人设"))
        val memCfg = hit("看一下记忆配置")
        assertTrue("记忆配置关键词应命中 memory_config_get", "memory_config_get" in memCfg)
        assertTrue("记忆配置关键词应命中 memory_config_set", "memory_config_set" in memCfg)
        assertTrue("委托协作关键词应命中 delegate_agent", "delegate_agent" in hit("把这项工作委托给其他助手协作"))
    }

    @Test
    fun `deprecated ui screen tools are not exposed alongside canonical screen family`() {
        val autoTools = padding + listOf(
            tool("screen_read"), tool("screen_permission_status"), tool("screen_open_settings"),
            tool("screen_tap"), tool("screen_tap_text"),
            tool("ui_get_page_info"), tool("ui_screenshot"), tool("ui_get_current_app"),
            tool("ui_click"), tool("ui_long_press"), tool("ui_swipe"),
            tool("ui_agent"),
        )
        val readHit = ToolExposurePolicy.filterToolsForRequest("看看屏幕上是什么", autoTools).map { it.name }.toSet()
        assertTrue("应暴露规范读屏工具 screen_read", "screen_read" in readHit)
        assertTrue("应暴露 screen_open_settings", "screen_open_settings" in readHit)
        assertFalse("不再并行暴露已废弃 ui_get_page_info", "ui_get_page_info" in readHit)
        assertFalse("不再并行暴露已废弃 ui_screenshot", "ui_screenshot" in readHit)

        val actionHit = ToolExposurePolicy.filterToolsForRequest("帮我点击按钮", autoTools).map { it.name }.toSet()
        assertTrue("应暴露规范点击工具 screen_tap", "screen_tap" in actionHit)
        assertTrue("应暴露规范点击工具 screen_tap_text", "screen_tap_text" in actionHit)
        assertFalse("不再并行暴露已废弃 ui_click", "ui_click" in actionHit)
        assertFalse("不再并行暴露已废弃 ui_long_press", "ui_long_press" in actionHit)
    }

    @Test
    fun `ghost tools are removed and screen_open_settings is categorized`() {
        assertTrue("幽灵工具 get_calendar_today 应已删除", ToolCategories.categoryOf("get_calendar_today") == null)
        assertTrue("幽灵工具 quick_note_search 应已删除", ToolCategories.categoryOf("quick_note_search") == null)
        assertTrue("screen_open_settings 应归类为 OPTIONAL", ToolCategories.categoryOf("screen_open_settings") == ToolCategory.OPTIONAL)
    }
}
