package io.zer0.muse.data.skill

import android.content.Context
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.util.SafePaths
import io.zer0.muse.util.copyZipEntryWithLimit
import io.zer0.muse.util.isStrictlyInside
import io.zer0.muse.util.readZipEntryWithLimit
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * `SKILL.md` 能力包的落盘与读取（P1-B）。
 *
 * 包解到 `filesDir/workspace/skills/<skillId>/`；技能记录仍以 `skills` 表为唯一真相，
 * `implementationKotlin` 存**相对路径**（`prompt_file:workspace/skills/<id>/SKILL.md`）而不是绝对路径 ——
 * 绝对路径在备份恢复/换设备后直接失效，也没必要把内部目录结构写进数据库。
 *
 * 渐进披露就落在这里：**列表只有 `name + description`，正文由 [instructionBody] 按需读**。
 * 哪天有人图省事把正文塞进列表，退化会以"回答变蠢"的形式被用户先发现。
 *
 * ZIP 的读取交给 [SkillPackageZip]：一个是"技能包怎么管"，一个是"怎么安全解一个压缩包"，
 * 混在一起只会让这个类越来越肥。
 */
class SkillPackageStore(context: Context) {

    private val appContext = context.applicationContext

    private val zip = SkillPackageZip()

    /** 导入 journal：清理上次进程被杀留下的半成品（P1-09）。 */
    private val journal = SkillImportJournal(File(appContext.filesDir, RELATIVE_ROOT))

    /** 包根目录。 */
    val root: File get() = File(appContext.filesDir, RELATIVE_ROOT)

    /** 某个技能的包目录（仅本机使用）。 */
    fun dirFor(skillId: String): File = File(root, skillId)

    /** 写进 `implementationKotlin` 的相对路径写法。 */
    fun relativeManifestPath(skillId: String): String = "$RELATIVE_ROOT/$skillId/$SKILL_FILE"

    internal suspend fun install(
        source: File,
        reservedIds: Set<String>,
        hasRow: suspend (String) -> Boolean,
        persist: suspend (List<Imported>) -> Unit,
    ): Outcome {
        val generation = ProcessWriteGate.generation
        return withContext(Dispatchers.IO) {
            importLock.withLock { installLocked(source, reservedIds, hasRow, persist, generation) }
        }
    }

    private suspend fun installLocked(
        source: File,
        reservedIds: Set<String>,
        hasRow: suspend (String) -> Boolean,
        persist: suspend (List<Imported>) -> Unit,
        generation: Long,
    ): Outcome {
        val staged = mutableListOf<Imported>()
        var committed = false
        try {
            ensureWritable(generation)
            val installed = journal.pendingIds().filter { hasRow(it) }.toSet()
            ensureWritable(generation)
            journal.recover(installed)
            val prepared = prepare(source)
            val packages = prepared.manifests.map { text ->
                val result = SkillPackage.parse(text)
                val definition = result.getOrNull()
                    ?: error((result as? io.zer0.common.Result.Error)?.message ?: "SKILL.md 无效")
                val id = deriveSkillId(definition.name)
                check(id !in reservedIds) { "技能名与内置工具重名。请修改 SKILL.md 中的 name 后重试。" }
                Imported(id, definition, dirFor(id))
            }
            check(packages.distinctBy(Imported::skillId).size == packages.size) { "包内有同名技能。请修改重复的 SKILL.md 名称后重试。" }
            for (item in packages) {
                check(!item.dir.exists() && !hasRow(item.skillId)) { existingPackageMessage(item.skillId) }
            }
            ensureWritable(generation)
            for (item in packages) {
                check(journal.begin(item.skillId, item.dir)) { "无法登记技能导入。请检查可用空间后重试。" }
                if (!item.dir.mkdir()) {
                    journal.commit(item.skillId)
                    error("无法创建技能目录。请检查存储空间或同名技能。")
                }
                staged += item
            }
            prepared.extract(packages.map(Imported::dir))
            currentCoroutineContext().ensureActive()
            ensureWritable(generation)
            // Once the Room insert starts, keep the related files until its outcome is known.
            withContext(NonCancellable) {
                ensureWritable(generation)
                persist(packages)
                committed = true
                packages.forEach { journal.commit(it.skillId) }
            }
            return Outcome(packages)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logger.w(TAG, "技能包导入失败：${error.javaClass.simpleName}")
            return Outcome(reason = error.message ?: "技能包导入失败")
        } finally {
            if (!committed && ProcessWriteGate.generation == generation && !ProcessWriteGate.restoring) {
                for (item in staged) {
                    if (delete(item.skillId) || !item.dir.exists()) journal.commit(item.skillId)
                }
            }
        }
    }

    private fun ensureWritable(generation: Long) {
        check(!ProcessWriteGate.restoring && ProcessWriteGate.generation == generation) { "数据正在恢复。恢复完成后再导入技能。" }
    }

    private data class Prepared(val manifests: List<String>, val extract: (List<File>) -> Unit)

    private fun prepare(source: File): Prepared {
        check(source.exists()) { "找不到技能包" }
        if (source.isDirectory) {
            val direct = File(source, SKILL_FILE)
            val directory = if (direct.isFile) source else source.listFiles()?.singleOrNull { it.isDirectory }
            val manifest = directory?.let { File(it, SKILL_FILE) }?.takeIf(File::isFile) ?: error(zip.missingManifestReason)
            val text = manifest.readText()
            return Prepared(listOf(text)) { targets ->
                check(manifest.parentFile?.copyRecursively(targets.single(), overwrite = false) == true) { "无法复制技能包文件" }
                check(File(targets.single(), SKILL_FILE).readText() == text) { "技能清单在导入时发生变化" }
            }
        }
        val scanned = zip.inspect(source).getOrThrow()
        return Prepared(scanned.skills.map(SkillPackageZip.Part::manifestText)) { targets -> zip.extractTo(scanned, targets) }
    }

    /** 读出技能正文（去掉 frontmatter）。文件缺失返回 null，由调用方给可读提示。 */
    fun instructionBody(skillId: String): String? {
        val manifest = File(dirFor(skillId), SKILL_FILE)
        if (!manifest.isFile) return null
        return SkillPackage.parse(manifest.readText()).getOrNull()?.body
    }

    /**
     * 按 `implementationKotlin` 里存的相对路径读正文。
     *
     * 只接受 `workspace/skills/<id>/SKILL.md` 这种形状，并且仍要过 [SafePaths] ——
     * 数据库里的值是用户可写的地方，不能因为"是自己存的"就当成可信输入。
     */
    fun instructionBodyByPath(relativeManifestPath: String): String? {
        if (!SafePaths.isSafeRelative(relativeManifestPath)) return null
        val base = appContext.filesDir
        val file = SafePaths.safeResolve(base, relativeManifestPath) ?: return null
        if (!file.isFile || !isStrictlyInside(file.canonicalPath, File(base, RELATIVE_ROOT).canonicalPath)) return null
        return SkillPackage.parse(file.readText()).getOrNull()?.body
    }

    /** 删除技能包目录（卸载/更新时调用）。 */
    fun delete(skillId: String): Boolean {
        if (!SafePaths.isSafeRelative(skillId) || '/' in skillId || '\\' in skillId) return false
        return runCatching {
            val dir = SafePaths.safeResolve(root, skillId)?.canonicalFile ?: return false
            if (dir.parentFile != root.canonicalFile || dir.name != skillId || !dir.isDirectory) return false
            dir.deleteRecursively().also { removed ->
                if (!removed) Logger.w(TAG, "未能完全移除技能目录")
            }
        }.onFailure { error -> Logger.w(TAG, "无法移除技能目录", error) }.getOrDefault(false)
    }

    private fun existingPackageMessage(skillId: String): String = "技能包已存在（id=$skillId）。先删除旧版本，或改 $SKILL_FILE 里的 name"

    /**
     * id **只由显示名派生**，不看来源文件夹叫什么。
     *
     * 这不是口味问题：带来源名时，同一个技能换个文件夹名（或者别人转发时改了名）
     * 就会派生出第二个 id —— 用户看到的是"我明明装了它，列表里冒出两个"，
     * 而"重复导入不覆盖"的保护也随之失效。显示名才是用户认得的那个身份。
     */
    internal fun deriveSkillId(displayName: String): String {
        val base = slugify(displayName).ifBlank { "skill" }.take(MAX_ID_BASE_CHARS)
        val candidate = base + "-" + digest(displayName)
        return if (SafePaths.isSafeRelative(candidate)) candidate else "skill-" + digest(displayName)
    }

    private val DASH_RUN = Regex("-+")

    private fun slugify(text: String): String = text.lowercase()
        .map { if (it.isLetterOrDigit() && it.code < 128) it else '-' }
        .joinToString("")
        .let { DASH_RUN.replace(it, "-") }
        .trim('-')

    private fun digest(text: String): String = MessageDigest.getInstance("SHA-1")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(8)

    /** 导入结果。 */
    internal data class Outcome(val packages: List<Imported> = emptyList(), val reason: String? = null)

    /** 一个已落盘的包。 */
    data class Imported(val skillId: String, val definition: SkillPackage.Parsed, val dir: File)

    companion object {
        /** 清单文件名（导入器写临时包时也要用同一个值，不能各写一份字面量）。 */
        const val SKILL_FILE_NAME = "SKILL.md"

        private const val TAG = "SkillPackageStore"
        private const val RELATIVE_ROOT = "workspace/skills"
        private const val SKILL_FILE = SKILL_FILE_NAME
        private const val MAX_ID_BASE_CHARS = 40
        private val importLock = Mutex()
    }
}

/**
 * 安全地读一个技能包 ZIP：**先扫名、后落盘**两趟，都不把整包读进内存。
 *
 * 两趟各有用途：
 *  - 第一趟只走条目名 + 读一个 `SKILL.md`（小文件），因此**一个字节都不写**就能拒掉穿越包，
 *    也能在决定目标目录之前拿到技能名；
 *  - 第二趟流式解压，逐条目限额（[copyZipEntryWithLimit]），zip 炸弹的体积只在解压后显现。
 *
 * 穿越判定交给 [SafePaths] —— 全仓只留那一份实现：这类校验写多份的结局，
 * 一定是某一次为了放宽别处只改了其中一份，另一份悄悄变成更宽松的那条。
 *
 * 符号链接条目不单独处理：`java.util.zip` 建不出符号链接，那种条目只会落成一个
 * "内容是路径字符串"的普通文件，跟随不了任何地方。
 */
internal class SkillPackageZip {

    /** 每个技能只取得声明目录下的资源。 */
    data class Part(val manifestText: String, val prefix: String, val entryNames: List<String>)
    data class Scanned(val source: File, val skills: List<Part>)

    val missingManifestReason: String get() = "$SKILL_FILE 不在包根目录（也不在唯一的单层子目录里）"

    /** 扫描并校验：条目名合法性、条目数、清单存在与可解析。 */
    fun inspect(source: File): Result<Scanned> = runCatching {
        ZipFile(source).use { zip ->
            val entries = zip.entries().asSequence().take(MAX_ZIP_ENTRIES + 1).toList()
            require(entries.size <= MAX_ZIP_ENTRIES) { "条目数超过 $MAX_ZIP_ENTRIES 上限" }
            val entriesByName = entries.filterNot { it.isDirectory }.associateBy { it.name.replace('\\', '/') }
            require(entriesByName.size == entries.count { !it.isDirectory }) { "技能包包含重复文件" }
            val names = entriesByName.keys.toList()
            require(names.all(SafePaths::isSafeRelative)) { "技能包包含不安全的路径（疑似目录穿越）" }
            fun readText(name: String): String = zip.getInputStream(checkNotNull(entriesByName[name])).use { input ->
                readZipEntryWithLimit(input, MAX_MANIFEST_BYTES, name).toString(Charsets.UTF_8)
            }
            val rootPrefix = commonTopLevelDir(names)
            val manifestPath = rootPrefix + CAPABILITY_MANIFEST
            val hasRootSkill = rootPrefix + SKILL_FILE in entriesByName
            val capability = if (manifestPath in entriesByName) {
                val manifest = runCatching { AppJson.parseToJsonElement(readText(manifestPath)) as? JsonObject }
                if (!hasRootSkill) manifest.getOrThrow() else manifest.getOrNull()
            } else {
                null
            }
            val prefixes = if (capability != null && capability.declaresCapabilityPackage()) {
                capabilityPackPrefixes(capability, names.map { it.removePrefix(rootPrefix) }).map { rootPrefix + it }
            } else {
                require(hasRootSkill) { missingManifestReason }
                listOf(rootPrefix)
            }
            Scanned(source, prefixes.map { prefix ->
                Part(readText(prefix + SKILL_FILE), prefix, names.filter { it.startsWith(prefix) })
            })
        }
    }

    /** 第二趟只读取检查过的文件，避免解压未选中的内容。 */
    fun extractTo(scanned: Scanned, targets: List<File>) {
        ZipFile(scanned.source).use { zip ->
            val entries = zip.entries().asSequence().take(MAX_ZIP_ENTRIES + 1).toList()
            require(entries.size <= MAX_ZIP_ENTRIES) { "技能包内容已变更" }
            val files = entries.filterNot { it.isDirectory }
            val entriesByName = files.associateBy { it.name.replace('\\', '/') }
            require(entriesByName.size == files.size) { "技能包包含重复文件" }
            var remaining = MAX_PACKAGE_BYTES
            for ((part, target) in scanned.skills.zip(targets)) {
                for (name in part.entryNames) {
                    val entry = checkNotNull(entriesByName[name]) { "技能包内容已变更" }
                    val relative = name.removePrefix(part.prefix)
                    val out = SafePaths.safeResolve(target, relative) ?: error("落盘路径被拒绝：$name")
                    out.parentFile?.mkdirs()
                    check(out.createNewFile()) { "技能包内有冲突的文件路径" }
                    val entryLimit = if (relative == SKILL_FILE) MAX_MANIFEST_BYTES else MAX_ENTRY_BYTES
                    remaining -= zip.getInputStream(entry).use { input ->
                        out.outputStream().use { output ->
                            copyZipEntryWithLimit(input, output, minOf(entryLimit, remaining), name)
                        }
                    }
                }
                check(File(target, SKILL_FILE).readText() == part.manifestText) { "技能清单在导入时发生变化" }
            }
        }
    }

    private fun capabilityPackPrefixes(manifest: JsonObject, names: List<String>): List<String> {
        require((manifest["schema"] as? JsonPrimitive)?.intOrNull == 1) { "技能包清单版本不受支持" }
        for (field in listOf("permissions", "tools", "pages", "settings")) {
            val declaration = manifest[field]
            require(declaration == null || (declaration is JsonArray && declaration.isEmpty())) {
                "此入口只导入纯技能，请先移除需要额外权限的功能"
            }
        }
        require(manifest["promptTransform"] == null || manifest["promptTransform"] == JsonNull) {
            "此入口只导入纯技能，不支持提示词脚本"
        }
        val skills = manifest["skills"] as? JsonArray ?: error("技能包未声明技能")
        require(skills.size in 1..MAX_SKILLS) { "技能包需要包含 1 到 $MAX_SKILLS 个技能" }
        val prefixes = skills.map { item ->
            val skill = item as? JsonObject ?: error("技能包清单中有无效的技能")
            val name = (skill["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val path = (skill["path"] as? JsonPrimitive)?.contentOrNull
            val prefix = "skills/$name/"
            require(SKILL_NAME.matches(name) && path == prefix.removeSuffix("/") && prefix + SKILL_FILE in names) {
                "技能包清单中的目录或 SKILL.md 无效"
            }
            prefix
        }
        require(prefixes.distinct().size == prefixes.size) { "技能包清单重复声明了同一个目录" }
        require(names.all { file ->
            if (file == CAPABILITY_MANIFEST || file.lowercase() in PACKAGE_DOCS) return@all true
            val prefix = prefixes.firstOrNull(file::startsWith) ?: return@all false
            file.removePrefix(prefix).split('/').none { it.equals("scripts", ignoreCase = true) } &&
                file.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS
        }) { "此入口只导入技能说明和文本资料" }
        return prefixes
    }

    /**
     * 所有条目共用同一个顶层目录时返回它（含结尾斜杠），否则返回空串。
     *
     * 必须**每个名字都含分隔符**才算有顶层目录：
     * 扁平包（根下就一个 `SKILL.md`）里没有 `/`，`substringBefore('/')` 会返回文件名本身，
     * 于是"SKILL.md"被当成目录名，清单路径变成 `SKILL.md/SKILL.md` —— 这个 bug 是被
     * 扁平 ZIP 的测试用例抓到的。
     */
    private fun commonTopLevelDir(names: List<String>): String {
        if (names.isEmpty() || names.any { !it.contains('/') }) return ""
        val first = names.first().substringBefore('/')
        if (first.isEmpty()) return ""
        return if (names.all { it.substringBefore('/') == first }) "$first/" else ""
    }

    private companion object {
        const val SKILL_FILE = "SKILL.md"
        const val CAPABILITY_MANIFEST = "manifest.json"
        const val MAX_ZIP_ENTRIES = 2_000
        const val MAX_SKILLS = 32
        const val MAX_ENTRY_BYTES = 8L * 1024 * 1024
        const val MAX_PACKAGE_BYTES = 128L * 1024 * 1024
        const val MAX_MANIFEST_BYTES = 64L * 1024
        val SKILL_NAME = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        val TEXT_EXTENSIONS = setOf("md", "txt", "json", "yaml", "yml", "csv")
        val PACKAGE_DOCS = setOf("readme", "readme.md", "license", "license.md", "license.txt", "changelog.md")
    }
}

private val capabilityDeclarations = setOf("skills", "permissions", "tools", "pages", "settings", "promptTransform")

internal fun JsonObject.declaresCapabilityPackage(): Boolean {
    val kind = this["kind"]
    if (kind != null) return (kind as? JsonPrimitive)?.contentOrNull == "capability"
    // A root skill may carry unrelated metadata. Only infer the default kind from a package declaration.
    return "schema" in this && capabilityDeclarations.any(::containsKey)
}
