package io.zer0.muse.data.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OperitToolPackageTest {
    @Test
    fun standalonePackageIsRecognizedOnlyForLocalImportAndRemainsUnsigned() {
        val bytes = pack()
        assertTrue(PluginPackageLoader.loadFromZip(bytes) is PluginPackageLoader.Result.Err)
        val result = PluginPackageLoader.loadFromZip(bytes, allowToolPkg = true)
        check(result is PluginPackageLoader.Result.Ok)
        val loaded = result.package_
        val decision = PluginSecurityGate.review(loaded)
        assertTrue(decision.allowed)
        assertFalse(decision.isInstallable)
        assertEquals("node", loaded.manifest.runtime)
        assertEquals("Word count", loaded.manifest.name)
        assertTrue(loaded.manifest.capabilities.isEmpty())
        val tool = loaded.manifest.tools.single()
        assertEquals("count_words", tool.name)
        assertTrue(PluginManager.skillId(loaded.manifest.id, tool.name).length <= 64)
        assertEquals("""["text"]""", tool.requiredJson)
        assertTrue(loaded.entryCode.contains("function ${tool.functionName}(args)"))
        assertTrue(loaded.entryCode.contains("await fn(args)"))
    }

    @Test
    fun unsupportedHostEntryAndHostDependenciesAreRejected() {
        val withMain = PluginPackageLoader.loadFromZip(pack(extraManifest = ""","main":"dist/main.js""""), allowToolPkg = true)
        assertTrue(withMain is PluginPackageLoader.Result.Err && withMain.reason.contains("宿主入口"))
        val needsApi = PluginPackageLoader.loadFromZip(pack(body = "exports.count_words = args => Tools.call(args);"), true)
        assertTrue(needsApi is PluginPackageLoader.Result.Err && needsApi.reason.contains("宿主 API"))
    }

    @Test
    fun invalidPathsAreRejectedBeforeConversion() {
        val result = PluginPackageLoader.loadFromZip(pack(entryName = "../words.js"), allowToolPkg = true)
        assertTrue(result is PluginPackageLoader.Result.Err && result.reason.contains("非法路径"))
    }

    private fun pack(
        extraManifest: String = "",
        entryName: String = "dist/words.js",
        body: String = "exports.count_words = ({ text }) => complete({ words: text.trim().split(/\\s+/).length });",
    ): ByteArray = ByteArrayOutputStream().also { buffer ->
        ZipOutputStream(buffer).use { zip ->
            val manifest = """
                {
                  "schema_version": 1,
                  "toolpkg_id": "org.example.words",
                  "version": "1.0.0",
                  "display_name": {"en": "Word count"},
                  "subpackages": [{"id": "words", "entry": "dist/words.js"}]$extraManifest
                }
            """.trimIndent()
            val script = """
                /* METADATA
                {"tools":[{"name":"count_words","description":"Count words","parameters":[
                  {"name":"text","type":"string","required":true}]}]}
                */
                $body
            """.trimIndent()
            for ((name, content) in mapOf("manifest.json" to manifest, entryName to script)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()
}
