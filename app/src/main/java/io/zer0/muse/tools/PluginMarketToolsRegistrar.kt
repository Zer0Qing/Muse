package io.zer0.muse.tools

import io.zer0.muse.data.plugin.market.PluginMarketToolGateway

/** Registers market tools. Installing requires a host-owned confirmation bound to the reviewed package. */
class PluginMarketToolsRegistrar(
    private val toolRegistry: ToolRegistry,
    private val marketService: PluginMarketToolGateway,
) {
    init {
        registerAll()
    }

    fun registerAll() {
        toolRegistry.register(
            ToolRegistry.ToolDef(
                name = TOOL_MARKET_SEARCH,
                description = "搜索 Muse 插件市场中的插件（外部工具/声明式皮肤包）。返回插件 id、名称、版本、说明、" +
                    "发行者与安装/信任状态。找到合适的插件后把关键信息展示给用户，再用 plugin_market_install 安装" +
                    "（安装会弹审批卡）。",
                parameters = mapOf("query" to "关键词（匹配 id/名称/说明）；留空列出全部"),
                required = emptySet(),
                category = "built-in",
                riskLevel = ToolRiskLevel.SAFE,
            ),
        ) { args ->
            marketService.search(args["query"].orEmpty())
        }

        toolRegistry.registerOutcomeWithContext(
            ToolRegistry.ToolDef(
                name = TOOL_MARKET_INSTALL,
                description = "请求安装市场插件。用 plugin_market_search 获取插件 ID。用户会在聊天中看到已核验的插件版本、发行者和能力，" +
                    "点击卡片后才安装。请等待卡片结果，用户在聊天里打字不代替确认。",
                parameters = mapOf("plugin_id" to "市场插件 ID"),
                required = setOf("plugin_id"),
                category = "built-in",
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args, context ->
            val id = args["plugin_id"].orEmpty().trim()
            val plan = context?.approvedPluginInstall?.claim(context.sessionId, id)
                ?: return@registerOutcomeWithContext ToolOutcome.error("插件安装未获本次确认，请在主对话中通过安装卡片确认。")
            marketService.installApproved(plan).fold(
                onSuccess = { ToolOutcome(it) },
                onFailure = { ToolOutcome.error("安装失败：${it.message ?: "安装提交失败"}") },
            )
        }

        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = TOOL_MARKET_UNINSTALL,
                description = "卸载一个已安装的插件（注册表、插件目录、归属技能与保留版本一并清理，不可恢复）。" +
                    "plugin_id 可用 plugin_market_search 获取，或让用户从插件管理页确认。执行会弹审批卡。",
                parameters = mapOf("plugin_id" to "已安装插件的 id"),
                required = setOf("plugin_id"),
                category = "built-in",
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args ->
            marketService.uninstall(args["plugin_id"].orEmpty()).fold(
                onSuccess = { ToolOutcome.ok(it) },
                onFailure = { ToolOutcome.error(it.message ?: "卸载未完成") },
            )
        }

        toolRegistry.registerOutcome(
            ToolRegistry.ToolDef(
                name = TOOL_MARKET_SET_ENABLED,
                description = "启用或停用已安装的插件。停用（enabled=false）只冻结插件及其技能，安装保留、可随时恢复；" +
                    "彻底不想要了再用 plugin_market_uninstall。执行会弹审批卡。",
                parameters = mapOf(
                    "plugin_id" to "已安装插件的 id",
                    "enabled" to "true=启用,false=停用",
                ),
                required = setOf("plugin_id", "enabled"),
                category = "built-in",
                parameterTypes = mapOf("enabled" to "boolean"),
                riskLevel = ToolRiskLevel.HIGH,
            ),
        ) { args ->
            val enabled = args["enabled"]?.lowercase()?.toBooleanStrictOrNull()
                ?: return@registerOutcome ToolOutcome.error("enabled 必须为 true 或 false")
            marketService.setEnabled(args["plugin_id"].orEmpty(), enabled).fold(
                onSuccess = { ToolOutcome.ok(it) },
                onFailure = { ToolOutcome.error(it.message ?: "插件状态更新未完成") },
            )
        }
    }

    companion object {
        /** 检索插件市场（只读）。 */
        const val TOOL_MARKET_SEARCH = "plugin_market_search"

        /** 安装插件（HIGH，走审批）。 */
        const val TOOL_MARKET_INSTALL = "plugin_market_install"

        /** 卸载已安装插件（HIGH，走审批）。 */
        const val TOOL_MARKET_UNINSTALL = "plugin_market_uninstall"

        /** 启用/停用已安装插件（HIGH，走审批）。 */
        const val TOOL_MARKET_SET_ENABLED = "plugin_market_set_enabled"
    }
}
