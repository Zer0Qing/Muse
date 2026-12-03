package io.zer0.muse.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BackupPreviewFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `startup removes interrupted previews without deleting active previews or other caches`() {
        val current = BackupPreviewFiles.create(folder.root)
        val interrupted = File(folder.root, "muse_restore_preview_previous_42.tmp").apply { createNewFile() }
        val other = File(folder.root, "muse-cloud-backup-42.tmp").apply { createNewFile() }

        BackupPreviewFiles.removeInterrupted(folder.root)

        assertTrue(current.isFile)
        assertFalse(interrupted.exists())
        assertTrue(other.isFile)
        PreparedBackupImport(
            current,
            PortableBackupPreview(null, BackupImportSummary(), isLegacy = true, hasSettings = false),
            password = null,
        ).close()
        assertFalse(current.exists())
    }
}
