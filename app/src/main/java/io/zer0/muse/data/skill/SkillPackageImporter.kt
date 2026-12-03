package io.zer0.muse.data.skill

import android.content.Context
import android.net.Uri
import io.zer0.muse.tools.SkillImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * 技能包导入的唯一入口，确保文件和对应技能记录一起发布。
 *
 * 为什么单独一个类：解析在 [SkillPackageStore]、落库在 [SkillRepository]、编码在 [SkillImporter]，
 * 三者的先后顺序与失败回滚才是用户会感知的部分 —— 放在 UI 里就变成"每个入口各写一遍"，
 * 而各写一遍的那几遍里，一定会有一遍忘了回滚。
 *
 * 三条不成文但重要的规矩：
 *  1. **落库失败要删掉已解包的目录**，否则磁盘上会留一份没有主人、界面也看不到的技能；
 *  2. **不覆盖同名包**（[SkillPackageStore] 已经拒了），宁可让用户先删；
 *  3. 指令正文**不过注入关键词黑名单** —— 这与既有提示词技能是同一口径（产品取舍见
 *     [SkillImporter] 的 safetyReview 注释）；长度上限仍然生效。
 */
class SkillPackageImporter(
    context: Context,
    private val repository: SkillRepository,
) {

    private val appContext = context.applicationContext
    private val store = SkillPackageStore(appContext)

    /** 导入结果。[Failed.reason] 必须能直接显示给用户。 */
    sealed interface Outcome {
        data class Installed(val skill: SkillEntity, val packageDir: File) : Outcome
        data class InstalledGroup(val skills: List<SkillEntity>) : Outcome
        data class Failed(val reason: String) : Outcome
    }

    data class Preview(val names: List<String>, val sha256: String)

    suspend fun previewUri(uri: Uri): Preview? = withContext(Dispatchers.IO) {
        val cache = uriToCacheFile(uri) ?: error("无法读取技能包或文件过大")
        try {
            val scanned = SkillPackageZip().inspect(cache).getOrNull() ?: return@withContext null
            val names = scanned.skills.map { SkillPackage.parse(it.manifestText).getOrThrow().name }
            Preview(names, io.zer0.common.Hashing.sha256Hex(cache))
        } finally {
            cache.delete()
            cache.parentFile?.delete()
        }
    }

    suspend fun importConfirmed(uri: Uri, preview: Preview): Outcome = withContext(Dispatchers.IO) {
        val cache = uriToCacheFile(uri) ?: return@withContext Outcome.Failed("无法读取技能包或文件过大")
        try {
            if (io.zer0.common.Hashing.sha256Hex(cache) != preview.sha256) {
                Outcome.Failed("技能包内容已变化，请重新选择并核对")
            } else importFile(cache)
        } finally {
            cache.delete()
            cache.parentFile?.delete()
        }
    }

    /** 从 SAF 等外部 Uri 导入：先整体落到缓存再解包，避免半读状态。 */
    suspend fun importUri(uri: Uri): Outcome = withContext(Dispatchers.IO) {
        val cache = uriToCacheFile(uri)
            ?: return@withContext Outcome.Failed(
                "无法导入：文件读不出来，或超过 ${MAX_IMPORT_BYTES / (1024 * 1024)}MB 上限" +
                    "（技能包应只含清单与少量参考文件）",
            )
        try {
            importFile(cache)
        } finally {
            cache.delete()
            cache.parentFile?.delete()
        }
    }

    /**
     * 导入"单个 `SKILL.md` 文件"这种最常见的情形：
     * 用户从聊天里收到一份 md，直接选它就行，不必自己压成 ZIP。
     */
    suspend fun importManifestText(text: String): Outcome = withContext(Dispatchers.IO) {
        val staging = File(appContext.cacheDir, "skill-md-${UUID.randomUUID()}")
        try {
            staging.mkdirs()
            File(staging, SkillPackageStore.SKILL_FILE_NAME).writeText(text)
            importFile(staging)
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * 归档下载器。抽成接口是为了能在**没有网络**的环境里验证整条链路
     * （解析 → 下载 → 解包 → 落库 → 清理），而不是只能靠真机碰运气。
     */
    fun interface ArchiveDownloader {
        /** @return null 表示成功；非 null 是可直接展示给用户的失败原因。 */
        suspend fun download(url: String, target: File): String?
    }

    /**
     * 从 GitHub 仓库地址安装技能包。
     *
     * 只接受 github.com（见 [SkillSourceUrl]）：让应用去下载任意 URL 等于把它变成内网探测器。
     */
    suspend fun importUrl(rawUrl: String, downloader: ArchiveDownloader = httpDownloader()): Outcome = withContext(Dispatchers.IO) {
        val github = when (val parsed = SkillSourceUrl.parse(rawUrl)) {
            is SkillSourceUrl.Parsed.Invalid -> return@withContext Outcome.Failed(parsed.reason)
            is SkillSourceUrl.Parsed.GitHub -> parsed
        }
        val staging = File(appContext.cacheDir, "skill-url-${UUID.randomUUID()}.zip")
        try {
            val failure = downloader.download(github.archiveUrl, staging)
            if (failure != null) Outcome.Failed(failure) else importFile(staging)
        } finally {
            staging.delete()
        }
    }

    /**
     * 默认下载器：https、有超时、有大小上限。
     *
     * 这里统一 catch 所有异常是有意的：网络失败的原因极其异质（DNS/证书/超时/断流），
     * 每一种都要把消息透传给用户；分类捕获只会让"未知失败"变成一句没信息量的兜底文案。
     */
    @Suppress("TooGenericExceptionCaught")
    private fun httpDownloader(): ArchiveDownloader = ArchiveDownloader { url, target ->
        var connection: java.net.HttpURLConnection? = null
        try {
            val request = java.net.URL(url).openConnection() as? java.net.HttpURLConnection
                ?: return@ArchiveDownloader "只接受 HTTPS 下载地址"
            connection = request.apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                requestMethod = "GET"
            }
            if (connection.url.protocol != "https") return@ArchiveDownloader "只接受 https 下载地址"
            val code = connection.responseCode
            if (code !in 200..299) return@ArchiveDownloader "下载失败：HTTP $code"
            val declared = connection.contentLengthLong
            if (declared > MAX_IMPORT_BYTES) {
                return@ArchiveDownloader "仓库归档过大（${declared / (1024 * 1024)}MB，上限 ${MAX_IMPORT_BYTES / (1024 * 1024)}MB）"
            }
            var total = 0L
            target.outputStream().use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(8 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_IMPORT_BYTES) {
                            return@ArchiveDownloader "仓库归档超过 ${MAX_IMPORT_BYTES / (1024 * 1024)}MB 上限，已中止"
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
            null
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            "下载失败：${error.message ?: error.javaClass.simpleName}"
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /** 从目录或 `.zip` 导入。 */
    suspend fun importFile(source: File): Outcome {
        var skills = emptyList<SkillEntity>()
        val imported = store.install(source, SkillImporter.RESERVED_IDS, hasRow = { repository.getById(it) != null }) { packages ->
            skills = packages.map { entityFor(it.skillId, it.definition) }
            repository.insertPackageSkills(skills)
        }
        return when (imported.packages.size) {
            0 -> Outcome.Failed(imported.reason ?: "技能包导入失败")
            1 -> Outcome.Installed(skills.single(), imported.packages.single().dir)
            else -> Outcome.InstalledGroup(skills)
        }
    }

    suspend fun uninstall(skill: SkillEntity) {
        if (SkillImporter.promptFilePath(skill.implementationKotlin) != null && store.dirFor(skill.id).exists()) {
            check(store.delete(skill.id)) { "无法删除技能文件，请重试" }
        }
        repository.delete(skill.id)
    }

    /** 技能被删除时一并回收它的包目录（非技能包是 no-op）。 */
    suspend fun deletePackageFor(skill: SkillEntity) {
        if (SkillImporter.promptFilePath(skill.implementationKotlin) == null) return
        store.delete(skill.id)
    }

    private fun entityFor(skillId: String, definition: SkillPackage.Parsed): SkillEntity = SkillEntity(
        id = skillId,
        name = definition.name,
        description = definition.description,
        parametersJson = SkillImporter.EMPTY_PARAMETERS_JSON,
        implementationKotlin = SkillImporter.encodePromptFile(store.relativeManifestPath(skillId)),
        category = CATEGORY,
    )

    /**
     * 把外部 Uri 落到缓存目录。
     *
     * 限额必须**边读边算**：先整份复制完再检查长度，等于让一个 10GB 的文件先把磁盘写满
     * 才想起说"太大了" —— 那不是拒绝，是自伤。
     */
    private fun uriToCacheFile(uri: Uri): File? {
        val staging = File(appContext.cacheDir, "skill-import-${UUID.randomUUID()}")
        val target = File(staging, "package.zip")
        val copied = runCatching {
            staging.mkdirs()
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(target).use { output -> copyWithLimit(input, output) }
            }
        }.getOrElse {
            target.delete()
            staging.delete()
            null
        }
        if (copied == null || copied > MAX_IMPORT_BYTES) {
            target.delete()
            staging.delete()
            return null
        }
        return target
    }

    private fun copyWithLimit(input: java.io.InputStream, output: java.io.OutputStream): Long {
        val buffer = ByteArray(CHUNK_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAX_IMPORT_BYTES) return total
            output.write(buffer, 0, read)
        }
        return total
    }

    private companion object {
        const val CATEGORY = "custom"

        /** 与 [SkillPackageStore] 的常量不同名，避免这里再复制一份路径拼接逻辑。 */
        const val MAX_IMPORT_BYTES = 32L * 1024 * 1024
        const val CHUNK_BYTES = 64 * 1024
    }
}
