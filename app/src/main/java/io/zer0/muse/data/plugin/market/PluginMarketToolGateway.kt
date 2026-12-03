package io.zer0.muse.data.plugin.market

/**
 * v2.0.1: 插件市场工具的能力边界。
 *
 * 工具层（`plugin_market_search` / `plugin_market_install`）只依赖本接口，
 * 不接触市场内部的下载/验签/安装实现（实现是 internal 的
 * [PluginMarketToolService]），避免把内部组件类型扩散到工具注册器与 Koin 之外。
 */
interface PluginMarketToolGateway {

    /** 检索插件目录；返回给模型阅读的文本清单。 */
    suspend fun search(query: String): String

    suspend fun prepareInstall(entryId: String): Result<PluginInstallPlan>

    suspend fun installApproved(plan: PluginInstallPlan): Result<String>

    fun discardInstall(plan: PluginInstallPlan)

    /** 卸载已安装插件（注册表、目录、归属技能与保留版本一并清理）。返回给模型阅读的结果。 */
    suspend fun uninstall(pluginId: String): Result<String>

    /** 启用/停用已安装插件（停用保留安装，可随时恢复）。返回给模型阅读的结果。 */
    suspend fun setEnabled(pluginId: String, enabled: Boolean): Result<String>
}
