package io.zer0.muse.backup

import io.zer0.muse.data.stats.AutoBackupHelper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AutoBackupRestorePreviewTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `legacy snapshots list only the stores they contain`() {
        val standalone = folder.newFile("legacy.db").apply { writeText("sqlite") }
        val standalonePreview = inspectAutoBackup(standalone)
        assertFalse(standalonePreview.includesSummaries)
        assertFalse(standalonePreview.includesFacts)
        assertFalse(standalonePreview.includesSettings)

        val bundle = snapshot(
            "legacy.zip",
            AutoBackupHelper.ENTITY_MUSE_DB to "sqlite",
            AutoBackupHelper.ENTITY_MEMORY_DB to "sqlite",
        )
        val bundlePreview = inspectAutoBackup(bundle)
        assertTrue(bundlePreview.includesSummaries)
        assertFalse(bundlePreview.includesFacts)
        assertFalse(bundlePreview.includesSettings)
    }

    @Test
    fun `current snapshots declare the complete scope and must survive unchanged until confirmation`() {
        val bundle = snapshot(
            "complete.zip",
            AutoBackupHelper.ENTITY_MUSE_DB to "sqlite",
            AutoBackupHelper.ENTITY_MEMORY_DB to "sqlite",
            AutoBackupHelper.ENTITY_FACTS_DB to "sqlite",
            AutoBackupHelper.ENTITY_SETTINGS to "{}",
            AutoBackupHelper.ENTITY_FORMAT to AutoBackupHelper.FORMAT_COMPLETE,
        )
        val preview = inspectAutoBackup(bundle)
        assertTrue(preview.includesSummaries)
        assertTrue(preview.includesFacts)
        assertTrue(preview.includesSettings)

        bundle.appendText("changed")
        assertThrows(IllegalStateException::class.java) { preview.checkStillAvailable() }
    }

    @Test
    fun `current snapshots with a missing required store fail preview`() {
        val bundle = snapshot(
            "incomplete.zip",
            AutoBackupHelper.ENTITY_MUSE_DB to "sqlite",
            AutoBackupHelper.ENTITY_FORMAT to AutoBackupHelper.FORMAT_COMPLETE,
        )
        assertThrows(IllegalStateException::class.java) { inspectAutoBackup(bundle) }
    }

    private fun snapshot(name: String, vararg entries: Pair<String, String>): File =
        folder.newFile(name).also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                entries.forEach { (entry, body) ->
                    zip.putNextEntry(ZipEntry(entry))
                    zip.write(body.encodeToByteArray())
                    zip.closeEntry()
                }
            }
        }
}
