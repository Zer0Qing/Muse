package io.zer0.muse.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class BackupCloudWriteGateWiringTest {

    @Test
    fun `cloud imports enter the process write gate before applying data`() {
        val source =
            listOf(
                Path.of("src/main/java/io/zer0/muse/backup/BackupService.kt"),
                Path.of("app/src/main/java/io/zer0/muse/backup/BackupService.kt"),
            )
                .firstOrNull(Files::exists)
                ?.let { Files.newBufferedReader(it).use { reader -> reader.readText() } }
                ?: error("BackupService.kt not found")

        val cloudPreview = source.substringAfter("internal suspend fun prepareCloudImport(")
            .substringBefore("private suspend fun prepareBackupFile")
        val preparedImport = source.substringAfter("internal suspend fun importPrepared(")
            .substringBefore("private suspend fun copyBackupForPreview")
        val directImport = source.substringAfter("private suspend fun importCloudBackup(")
            .substringBefore("suspend fun restoreFromAutoBackup")

        assertTrue(cloudPreview.contains("downloadBackupTo"))
        assertFalse(cloudPreview.contains("withBackupImportWriteGate"))
        assertTrue(preparedImport.indexOf("withBackupImportWriteGate") in 0 until preparedImport.indexOf("importReader("))
        assertTrue(directImport.indexOf("withBackupImportWriteGate") in 0 until directImport.indexOf("importReader("))
    }
}
