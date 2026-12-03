package io.zer0.muse.data.skill

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.tools.SkillImporter
import io.zer0.muse.tools.SkillManagementToolsImpl
import io.zer0.muse.util.SafePaths
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `SKILL.md` 能力包导入与按需读取的回归（P1-B）。
 *
 * 三条我最在意的性质：
 *  1. **穿越包一个字节都不能落盘**；
 *  2. **正文不进数据库**，只存相对路径，用时才读（渐进披露的地基）；
 *  3. 重复导入不覆盖 —— 覆盖会把"更新"和"重装"两种意图混成一个动作。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SkillPackageStoreTest {

    private lateinit var context: Context
    private lateinit var store: SkillPackageStore

    private val manifest = """
        ---
        name: 周报整理
        description: 把本周会话要点整理成三段式周报
        ---

        第一步：读本周记录。
        第二步：按「进展 / 风险 / 下周」三段输出。
    """.trimIndent()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        store = SkillPackageStore(context)
    }

    @Test
    fun `directory package imports and body is read from disk, not from the db`() {
        val source = Files.createTempDirectory("pkg-dir").toFile()
        File(source, "SKILL.md").writeText(manifest)
        File(source, "references").mkdirs()
        File(source, "references/detail.md").writeText("细节")

        val outcome = install(source)
        val imported = outcome.packages.singleOrNull()

        assertTrue("导入应成功: ${outcome.reason}", imported != null)
        val skillId = requireNotNull(imported).skillId
        assertEquals(manifestBody(), store.instructionBody(skillId))
        assertTrue(File(store.dirFor(skillId), "references/detail.md").isFile)
    }

    @Test
    fun `implementation stores a relative path and the body is resolved lazily`() {
        val source = Files.createTempDirectory("pkg-rel").toFile()
        File(source, "SKILL.md").writeText(manifest)
        val skillId = requireNotNull(install(source).packages.singleOrNull()).skillId

        val stored = SkillImporter.encodePromptFile(store.relativeManifestPath(skillId))

        assertTrue("应以 prompt_file: 前缀编码", SkillImporter.isPromptSkill(stored))
        assertEquals("存相对路径，不能是绝对路径", true, !stored.contains(context.filesDir.absolutePath))
        assertEquals(
            manifestBody(),
            SkillPackageStore(context).instructionBodyByPath(
                requireNotNull(SkillImporter.promptFilePath(stored)),
            ),
        )
    }

    @Test
    fun `traversal zip is refused without writing a single byte`() {
        val zip = tempZip("evil.zip") { out ->
            out.putNextEntry(ZipEntry("SKILL.md"))
            out.write(manifest.toByteArray())
            out.closeEntry()
            out.putNextEntry(ZipEntry("../escaped.txt"))
            out.write("pwned".toByteArray())
            out.closeEntry()
        }

        val outcome = install(zip)

        assertFalse("穿越包必须被拒", outcome.packages.isNotEmpty())
        assertTrue("原因要说清是路径非法: ${outcome.reason}", outcome.reason?.contains("穿越") == true)
        assertFalse("不能留下半个目录", store.dirFor("evil").exists())
    }

    @Test
    fun `zip with a single top level folder still imports`() {
        val zip = tempZip("wrapped.zip") { out ->
            out.putNextEntry(ZipEntry("my-skill/SKILL.md"))
            out.write(manifest.toByteArray())
            out.closeEntry()
            out.putNextEntry(ZipEntry("my-skill/references/detail.md"))
            out.write("细节".toByteArray())
            out.closeEntry()
        }

        val imported = install(zip).packages.singleOrNull()

        assertTrue("应接受带单层顶层目录的包", imported != null)
        assertTrue(File(requireNotNull(imported).dir, "SKILL.md").isFile)
        // 顶层目录被剥掉：包内容直接落在 skillId 目录下，不多一层
        assertTrue(File(imported.dir, "references/detail.md").isFile)
    }

    @Test
    fun `declared capability skill imports its own manifest and text resources`() {
        val zip = capabilityZip()
        val outcome = install(zip)
        val imported = requireNotNull(outcome.packages.singleOrNull()) { outcome.reason.orEmpty() }

        assertEquals(manifestBody(), store.instructionBody(imported.skillId))
        assertTrue(File(imported.dir, "references/detail.md").isFile)
        assertFalse(File(imported.dir, "manifest.json").exists())
    }

    @Test
    fun `a wrapped capability manifest can omit its default kind`() {
        val zip = packageZip(
            "export/manifest.json" to """{"schema":1,"skills":[{"name":"weekly-report","path":"skills/weekly-report"}]}""",
            "export/skills/weekly-report/SKILL.md" to manifest,
            "export/skills/weekly-report/references/detail.md" to "材料",
        )

        val outcome = install(zip)
        val imported = requireNotNull(outcome.packages.singleOrNull()) { outcome.reason.orEmpty() }
        assertEquals(manifestBody(), store.instructionBody(imported.skillId))
        assertEquals("材料", File(imported.dir, "references/detail.md").readText())
        assertFalse(File(imported.dir, "manifest.json").exists())
    }

    @Test
    fun `a root skill cannot hide script declarations when kind is omitted`() {
        val declarations = listOf(
            """{"schema":1,"tools":[{"name":"weekly","script":"scripts/weekly.sh"}]}""",
            """{"schema":1,"skills":[],"promptTransform":"scripts/transform.sh"}""",
        )
        for (declaration in declarations) {
            val outcome = install(packageZip("SKILL.md" to manifest, "manifest.json" to declaration))

            assertTrue(outcome.reason.orEmpty(), outcome.reason?.contains("此入口只导入纯技能") == true)
            assertTrue(outcome.packages.isEmpty())
            assertTrue(store.root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun `an explicit capability package declaring tools is refused by the skill entry`() {
        // 显式 kind 与省略 kind 必须走同一条判定：两条路径分叉过一次，就会出现
        // 「省略 kind 被拒、写清楚反而能装上」的绕过。
        val declarations = listOf(
            """{"schema":1,"kind":"capability","skills":[{"name":"weekly-report","path":"skills/weekly-report"}],
                "tools":[{"name":"weekly","script":"scripts/weekly.sh"}]}""",
            """{"schema":1,"kind":"capability","skills":[{"name":"weekly-report","path":"skills/weekly-report"}],
                "permissions":["run-scripts"]}""",
        )
        for (declaration in declarations) {
            val outcome = install(
                packageZip(
                    "manifest.json" to declaration,
                    "skills/weekly-report/SKILL.md" to manifest,
                ),
            )

            assertTrue(outcome.reason.orEmpty(), outcome.reason?.contains("此入口只导入纯技能") == true)
            assertTrue(outcome.packages.isEmpty())
            assertTrue(store.root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun `an explicitly non-capability package imports as a plain skill`() {
        val metadata = """{"schema":1,"kind":"skill","description":"local reference"}"""
        val outcome = install(packageZip("SKILL.md" to manifest, "manifest.json" to metadata))

        val imported = requireNotNull(outcome.packages.singleOrNull()) { outcome.reason.orEmpty() }
        assertEquals(manifestBody(), store.instructionBody(imported.skillId))
        assertEquals("非 capability 的清单按普通资料保留", metadata, File(imported.dir, "manifest.json").readText())
    }

    @Test
    fun `a capability package with an undeclared script directory is refused`() {
        // kind 省略、包级声明里没有 tools，但目录里塞了 scripts/ —— 技能入口不能靠
        // "清单没写" 就当它没有可执行内容。
        val zip = packageZip(
            "manifest.json" to """{"schema":1,"skills":[{"name":"weekly-report","path":"skills/weekly-report"}]}""",
            "skills/weekly-report/SKILL.md" to manifest,
            "skills/weekly-report/scripts/weekly.sh" to "echo fixture",
        )

        val outcome = install(zip)

        assertTrue(outcome.reason.orEmpty(), outcome.reason?.contains("只导入技能说明") == true)
        assertTrue(outcome.packages.isEmpty())
        assertTrue(store.root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `unknown capability schema cannot fall back to a root skill`() {
        val zip = packageZip("SKILL.md" to manifest, "manifest.json" to """{"schema":2,"skills":[]}""")

        val outcome = install(zip)
        assertTrue(outcome.reason.orEmpty(), outcome.reason?.contains("版本") == true)
        assertTrue(outcome.packages.isEmpty())
        assertTrue(store.root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a plain root skill keeps unrelated JSON metadata`() {
        val metadata = """{"schema":1,"description":"local reference"}"""
        val outcome = install(packageZip("SKILL.md" to manifest, "manifest.json" to metadata))

        val imported = requireNotNull(outcome.packages.singleOrNull()) { outcome.reason.orEmpty() }
        assertEquals(manifestBody(), store.instructionBody(imported.skillId))
        assertEquals(metadata, File(imported.dir, "manifest.json").readText())
    }

    @Test
    fun `capability skill import rejects executable files even when the manifest omits them`() {
        val outcome = install(capabilityZip(includeScript = true))

        assertFalse(outcome.packages.isNotEmpty())
        assertTrue(outcome.reason?.contains("只导入技能说明") == true)
        assertTrue(store.root.listFiles().orEmpty().isEmpty())
    }

    private fun capabilityZip(includeScript: Boolean = false): File = tempZip("capability.zip") { out ->
        val entries = mutableMapOf(
            "manifest.json" to """{"schema":1,"kind":"capability","skills":[{"name":"weekly-report","path":"skills/weekly-report"}]}""",
            "skills/weekly-report/SKILL.md" to manifest,
            "skills/weekly-report/references/detail.md" to "写出一条可完成的下一步。",
        )
        if (includeScript) entries["skills/weekly-report/scripts/fixture.sh"] = "echo fixture"
        entries.forEach { (name, body) ->
            out.putNextEntry(ZipEntry(name))
            out.write(body.toByteArray())
            out.closeEntry()
        }
    }

    @Test
    fun `missing manifest is refused with an actionable reason`() {
        val zip = tempZip("empty.zip") { out ->
            out.putNextEntry(ZipEntry("readme.txt"))
            out.write("没有清单".toByteArray())
            out.closeEntry()
        }

        val reason = install(zip).reason

        assertTrue("要说清清单应在哪: $reason", reason?.contains("SKILL.md") == true && reason.contains("根目录"))
    }

    @Test
    fun `re-import of the same package is refused instead of overwriting`() {
        // 两次导入用**不同的来源目录名**：id 只认显示名，所以仍必须判定为同一个技能
        val first = Files.createTempDirectory("pkg-a").toFile()
        File(first, "SKILL.md").writeText(manifest)
        val skillId = requireNotNull(install(first).packages.singleOrNull()).skillId
        val second = Files.createTempDirectory("totally-different-name").toFile()
        File(second, "SKILL.md").writeText(manifest)

        val outcome = install(second)

        assertFalse("同名包重复导入必须被拒: ${outcome.reason}", outcome.packages.isNotEmpty())
        assertTrue("要给出怎么办: ${outcome.reason}", outcome.reason?.contains("删除旧版本") == true)
        assertEquals("原包内容不受影响", manifestBody(), store.instructionBody(skillId))
    }

    @Test
    fun `body lookup rejects unsafe or outside paths`() {
        assertNull(store.instructionBodyByPath("../../etc/passwd"))
        assertNull(store.instructionBodyByPath("/absolute/SKILL.md"))
        assertNull(store.instructionBodyByPath("workspace/skills/nosuch/SKILL.md"))
    }

    @Test
    fun `execPromptSkill renders the package body for the model`() {
        val source = Files.createTempDirectory("pkg-exec").toFile()
        File(source, "SKILL.md").writeText(manifest)
        val skillId = requireNotNull(install(source).packages.singleOrNull()).skillId
        val skill = SkillEntity(
            id = skillId,
            name = "周报整理",
            description = "把本周会话要点整理成三段式周报",
            implementationKotlin = SkillImporter.encodePromptFile(store.relativeManifestPath(skillId)),
        )

        val rendered = SkillManagementToolsImpl(context, skillRepository = null)
            .execPromptSkill(skill, mapOf("input" to "本周做了 X"))

        assertTrue("正文要真的被读出来: $rendered", rendered.contains("第二步：按「进展 / 风险 / 下周」三段输出"))
        assertTrue("输入要带进去: $rendered", rendered.contains("本周做了 X"))
    }

    @Test
    fun `shared path guard rejects the whole traversal family`() {
        listOf("../x", "/abs/x", "a/../b", "a//b", ".\\x", "C:\\x", "").forEach { bad ->
            assertFalse("应判不安全: $bad", SafePaths.isSafeRelative(bad))
        }
        assertTrue(SafePaths.isSafeRelative("SKILL.md"))
        assertTrue(SafePaths.isSafeRelative("references/detail.md"))
    }

    @Test
    fun `safeResolve keeps results inside the parent`() {
        val parent = Files.createTempDirectory("resolve-parent").toFile()
        val inside = SafePaths.safeResolve(parent, "a/b.txt")
        val outside = SafePaths.safeResolve(parent, "a/../../outside.txt")

        assertEquals(true, inside != null && inside.absoluteFile.canonicalPath.startsWith(parent.absolutePath))
        assertNull("越界解析必须返回 null", outside)
    }

    private fun install(file: File) = runBlocking {
        store.install(file, reservedIds = emptySet(), hasRow = { false }) { }
    }

    private fun manifestBody(): String = requireNotNull(SkillPackage.parse(manifest).getOrNull()).body

    private fun packageZip(vararg entries: Pair<String, String>): File = tempZip("skills.zip") { out ->
        entries.forEach { (name, text) ->
            out.putNextEntry(ZipEntry(name))
            out.write(text.toByteArray())
            out.closeEntry()
        }
    }

    private fun tempZip(name: String, write: (ZipOutputStream) -> Unit): File {
        val file = File(Files.createTempDirectory("pkg-zip").toFile(), name)
        ZipOutputStream(FileOutputStream(file)).use { zip -> write(zip) }
        return file
    }
}
