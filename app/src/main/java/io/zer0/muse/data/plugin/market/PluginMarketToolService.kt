package io.zer0.muse.data.plugin.market

import android.content.Context
import io.zer0.muse.data.plugin.PluginManager
import io.zer0.muse.data.plugin.PluginSecurityGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Prepares market installs for a host confirmation. Tool arguments never grant publisher trust. */
internal class PluginMarketToolService(
    private val context: Context,
    private val pluginManager: PluginManager,
    private val marketSettings: PluginMarketSettings,
    private val trustRoots: PluginMarketTrustRoots,
    private val repository: PluginCatalogRepository,
) : PluginMarketToolGateway {

    private val downloadClient = PluginDownloadClient(
        stagingDir = File(context.cacheDir, "plugin_market_staging"),
    )
    private val installer = PluginMarketInstaller(pluginManager)

    /** 检索插件目录；返回给模型阅读的文本清单。 */
    override suspend fun search(query: String): String {
        val catalog = ensureCatalog().getOrElse { error ->
            return "插件市场暂时不可用：${error.message ?: "未知错误"}"
        }
        return renderSearchResult(catalog, query)
    }

    override suspend fun prepareInstall(entryId: String): Result<PluginInstallPlan> {
        val id = entryId.trim()
        if (id.isBlank()) return Result.failure(InstallFailed("缺少插件 ID"))
        var stagedFile: File? = null
        var retained = false
        return try {
            val catalog = ensureCatalog().getOrThrow()
            val staged = requireStaged(catalog, id)
            stagedFile = staged.artifact.file
            val decision = requireAllowed(reviewArtifact(staged.artifact))
            val plan = buildPlan(catalog, staged.entry, staged.artifact, decision)
            retained = true
            Result.success(plan)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            if (!retained) stagedFile?.let { PluginDownloadClient.discardStagedArtifact(it) }
        }
    }

    override suspend fun installApproved(plan: PluginInstallPlan): Result<String> = try {
        withContext(Dispatchers.IO) {
            installer.confirmAndInstall(plan, trustPublisher = plan.preview.requiresPublisherTrust)
                .map { installed -> "已安装插件：${installed.name} v${installed.version}（${installed.id}）。" }
        }
    } finally {
        discardInstall(plan)
    }

    override fun discardInstall(plan: PluginInstallPlan) = installer.discard(plan)

    /** 卸载已安装插件；返回给模型阅读的执行结果。 */
    override suspend fun uninstall(pluginId: String): Result<String> {
        val id = pluginId.trim()
        if (id.isBlank()) return Result.failure(IllegalArgumentException("缺少 plugin_id"))
        val installed = pluginManager.list().firstOrNull { it.id == id }
            ?: return Result.failure(IllegalStateException("插件未安装：$id"))
        return pluginManager.uninstall(id).map { "已卸载插件「${installed.name}」($id)。" }
    }

    /** 启用/停用已安装插件；返回给模型阅读的执行结果。 */
    override suspend fun setEnabled(pluginId: String, enabled: Boolean): Result<String> {
        val id = pluginId.trim()
        if (id.isBlank()) return Result.failure(IllegalArgumentException("缺少 plugin_id"))
        val installed = pluginManager.list().firstOrNull { it.id == id }
            ?: return Result.failure(IllegalStateException("插件未安装：$id"))
        return pluginManager.setEnabled(id, enabled).map {
            if (enabled) "已启用插件「${installed.name}」($id)。"
            else "已停用插件「${installed.name}」($id)。"
        }
    }

    // ── 检索 ─────────────────────────────────────────────────────────────

    private fun renderSearchResult(catalog: SignedPluginCatalog, query: String): String {
        val entries = catalog.payload.installableEntries
        val installedById = pluginManager.list().associateBy { it.id }
        val trustedPublishers = pluginManager.trustedPublishers()
        val keyword = query.trim().lowercase()
        val matched = if (keyword.isEmpty()) {
            entries
        } else {
            entries.filter { entry ->
                entry.id.lowercase().contains(keyword) ||
                    entry.name.lowercase().contains(keyword) ||
                    entry.description.lowercase().contains(keyword)
            }
        }
        if (matched.isEmpty()) {
            return if (entries.isEmpty()) {
                "插件市场目前没有可安装的插件。"
            } else {
                "没有匹配「$query」的插件。"
            }
        }
        val builder = StringBuilder()
        builder.appendLine("插件市场 ${entries.size} 个插件，匹配 ${matched.size} 个：")
        matched.take(MAX_SEARCH_RESULTS).forEach { entry ->
            val installedVersion = installedById[entry.id]?.version
            val publisherTrusted = trustedPublishers.any { publisher ->
                publisher.publisherId == entry.publisherId &&
                    publisher.fingerprint.equals(entry.publisherKeyFingerprint, ignoreCase = true)
            }
            builder.appendLine(
                "- ${entry.id} v${entry.version}「${entry.name}」：${entry.description.take(DESCRIPTION_LIMIT)}" +
                    "（发行者 ${entry.publisherId}" +
                    (if (publisherTrusted) "，已受信任" else "，未受本机信任") +
                    "；" + (if (installedVersion != null) "已安装 v$installedVersion" else "未安装") + "）",
            )
        }
        if (matched.size > MAX_SEARCH_RESULTS) {
            builder.appendLine("（共 ${matched.size} 个，仅列出前 $MAX_SEARCH_RESULTS 个）")
        }
        builder.append("用 plugin_market_install 请求安装。请等待用户核对并操作聊天中的安装卡片。")
        return builder.toString()
    }

    // ── 安装 ─────────────────────────────────────────────────────────────

    /** 定位目录条目并下载产物到 staging（大小/摘要校验在下载客户端内完成）；失败抛 [InstallFailed]。 */
    private suspend fun requireStaged(catalog: SignedPluginCatalog, id: String): StagedPlugin {
        val entry = catalog.payload.installableEntries.firstOrNull { it.id == id }
            ?: throw InstallFailed("安装失败：目录中不存在插件 $id（先用 plugin_market_search 检索确认 id）。")
        val download = withContext(Dispatchers.IO) { downloadClient.download(entry) }
        val artifact = download.artifact ?: throw InstallFailed(download.error ?: "插件下载失败")
        return StagedPlugin(entry, artifact)
    }

    /** 审查插件包（结构/能力/发行者签名）；异常或不可预览时抛 [InstallFailed]。 */
    private suspend fun reviewArtifact(artifact: DownloadedArtifact): PluginSecurityGate.Decision =
        pluginManager.reviewFromFile(artifact.file).getOrElse { error ->
            throw InstallFailed("安装失败：${error.message ?: "插件审查失败"}")
        }

    /** 拒绝不可安装的审查结果：市场包必须签名有效且未被篡改。 */
    private fun requireAllowed(decision: PluginSecurityGate.Decision): PluginSecurityGate.Decision {
        if (!decision.allowed) {
            throw InstallFailed("安装失败：${decision.reason ?: "插件未通过安全审查"}")
        }
        if (decision.signature.status == PluginSecurityGate.SignatureStatus.UNSIGNED) {
            throw InstallFailed("安装失败：市场包必须带有发行者签名。")
        }
        return decision
    }

    /** 用当前信任根构造安装计划；目录校验失败抛 [InstallFailed]。 */
    private fun buildPlan(
        catalog: SignedPluginCatalog,
        entry: PluginCatalogEntry,
        artifact: DownloadedArtifact,
        decision: PluginSecurityGate.Decision,
    ): PluginInstallPlan {
        val coordinator = PluginInstallCoordinator(
            trustRootKeys = trustRoots.current(),
            lastAcceptedSequence = { catalogId -> repository.lastAcceptedSequence(catalogId) },
        )
        return when (
            val planResult = coordinator.preparePlan(
                signedCatalog = catalog,
                entryId = entry.id,
                stagedFile = artifact.file,
                artifactSha256 = artifact.sha256,
                reviewedPackage = PluginInstallCoordinator.PluginPackageReview(
                    preview = decision.preview,
                    contentSha256 = decision.preview.contentSha256,
                ),
            )
        ) {
            is InstallPlanResult.Ready -> planResult.plan
            is InstallPlanResult.Rejected -> throw InstallFailed("安装失败：${planResult.reason}")
        }
    }

    // ── 目录与信任 ───────────────────────────────────────────────────────

    /**
     * 确保目录可用：优先使用本地已验签缓存；缓存不可用时按当前配置刷新一次。
     *
     * 缓存可用时不做网络刷新（与插件管理页打开时的行为一致），避免每次搜索都等网络；
     * 缓存缺失/过期/损坏时刷新，失败返回具体原因。
     */
    private suspend fun ensureCatalog(): Result<SignedPluginCatalog> {
        trustRoots.reload()
        val cached = repository.loadCache().signedCatalog
        if (cached != null) return Result.success(cached)
        val url = marketSettings.catalogUrl()
        return if (url.isBlank()) {
            Result.failure(IllegalStateException("插件目录未配置"))
        } else {
            when (val refreshed = repository.refresh(url)) {
                is CatalogRefreshResult.Updated -> Result.success(refreshed.signedCatalog)
                is CatalogRefreshResult.Rejected ->
                    Result.failure(IllegalStateException("目录刷新失败：${refreshed.reason}"))
                CatalogRefreshResult.NotConfigured ->
                    Result.failure(IllegalStateException("插件目录未配置"))
            }
        }
    }

    /** 已下载并落 staging 的插件（目录条目 + 本地产物）。 */
    private data class StagedPlugin(
        val entry: PluginCatalogEntry,
        val artifact: DownloadedArtifact,
    )

    /** Carries the first actionable preparation failure. */
    private class InstallFailed(message: String) : Exception(message)

    private companion object {
        const val MAX_SEARCH_RESULTS = 30
        const val DESCRIPTION_LIMIT = 120
    }
}
