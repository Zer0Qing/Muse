package io.zer0.muse.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import android.content.Context
import io.mockk.every
import io.mockk.mockk
import java.io.File

class AutoBackupDatabaseRecoveryTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun restoreReturnsOriginalDatabaseAndWalAfterLateFailure() {
        val main = files.newFile("muse.db").apply { writeText("old") }
        val wal = files.newFile("muse.db-wal").apply { writeText("committed") }
        val memory = File(files.root, "memory.db")
        val snapshot = files.newFile("snapshot.db").apply { writeText("incoming") }
        val recoveryDir = File(files.root, "recovery")
        val recovery = AutoBackupDatabaseRecovery.capture(listOf(main, memory), recoveryDir)

        AutoBackupDatabaseRecovery.replace(snapshot, main)
        AutoBackupDatabaseRecovery.replace(snapshot, memory)
        assertEquals("incoming", main.readText())
        assertFalse(wal.exists())

        val newJournal = File(files.root, "muse.db-journal").apply { writeText("new") }
        recovery.restore()

        assertEquals("old", main.readText())
        assertEquals("committed", wal.readText())
        assertFalse(newJournal.exists())
        assertFalse(memory.exists())
        assertEquals("old", File(recoveryDir, "muse.db").readText())
    }

    @Test
    fun interruptedRestoreRecoversDatabaseWalAndSettingsBeforeStartup() {
        val databases = files.newFolder("databases")
        val appFiles = files.newFolder("files")
        val main = File(databases, "muse.db").apply { writeText("old") }
        val wal = File(databases, "muse.db-wal").apply { writeText("committed") }
        val settings = File(appFiles, "datastore/muse_settings.preferences_pb")
        settings.parentFile?.mkdirs()
        settings.writeText("old settings")
        val recovery = File(appFiles, "auto_restore_recovery_test")
        AutoBackupDatabaseRecovery.captureDurable(listOf(main), recovery, settings)
        assertTrue(AutoBackupDatabaseRecovery.hasUncommittedRecovery(appFiles))
        main.writeText("partial new")
        wal.delete()
        settings.writeText("new settings")
        val context = mockk<Context>()
        every { context.filesDir } returns appFiles
        every { context.getDatabasePath(any()) } answers { File(databases, firstArg<String>()) }

        AutoBackupDatabaseRecovery.recoverPending(context)

        assertEquals("old", main.readText())
        assertEquals("committed", wal.readText())
        assertEquals("old settings", settings.readText())
        assertFalse(recovery.exists())
        assertFalse(AutoBackupDatabaseRecovery.hasUncommittedRecovery(appFiles))
    }

    @Test
    fun interruptionAtEachReplacementStageRestoresAllThreeDatabases() {
        for (stage in 1..3) {
            val databases = files.newFolder("databases-$stage")
            val appFiles = files.newFolder("files-$stage")
            val targets = listOf("muse.db", "memory.db", "facts.db").map { name ->
                File(databases, name).apply { writeText("old-$name") }
            }
            val settings = File(appFiles, "datastore/muse_settings.preferences_pb")
            settings.parentFile?.mkdirs()
            settings.writeText("old settings")
            val recovery = File(appFiles, "auto_restore_recovery_test")
            AutoBackupDatabaseRecovery.captureDurable(targets, recovery, settings)
            targets.take(if (stage == 1) 1 else 3).forEach { it.writeText("new") }
            if (stage == 3) settings.writeText("new settings")
            val context = mockk<Context>()
            every { context.filesDir } returns appFiles
            every { context.getDatabasePath(any()) } answers { File(databases, firstArg<String>()) }

            AutoBackupDatabaseRecovery.recoverPending(context)

            targets.forEach { assertEquals("old-${it.name}", it.readText()) }
            assertEquals("old settings", settings.readText())
            assertFalse(recovery.exists())
        }
    }

    @Test
    fun corruptRecoveryIsRejectedBeforeAnyFileIsReplaced() {
        val databases = files.newFolder("databases")
        val appFiles = files.newFolder("files")
        val main = File(databases, "muse.db").apply { writeText("old") }
        val settings = File(appFiles, "datastore/muse_settings.preferences_pb")
        settings.parentFile?.mkdirs()
        settings.writeText("old settings")
        val recovery = File(appFiles, "auto_restore_recovery_test")
        AutoBackupDatabaseRecovery.captureDurable(listOf(main), recovery, settings)
        main.writeText("new")
        File(recovery, settings.name).writeText("damaged")
        val context = mockk<Context>()
        every { context.filesDir } returns appFiles
        every { context.getDatabasePath(any()) } answers { File(databases, firstArg<String>()) }

        assertThrows(IllegalStateException::class.java) { AutoBackupDatabaseRecovery.recoverPending(context) }
        assertEquals("new", main.readText())
        assertTrue(recovery.exists())
    }

    @Test
    fun inaccessibleRecoveryDirectoryDoesNotAssumeNoPendingRestore() {
        val missing = File(files.root, "missing")
        assertThrows(IllegalStateException::class.java) {
            AutoBackupDatabaseRecovery.hasUncommittedRecovery(missing)
        }
    }

    @Test
    fun committedRestoreKeepsNewFiles() {
        val databases = files.newFolder("databases")
        val appFiles = files.newFolder("files")
        val main = File(databases, "muse.db").apply { writeText("old") }
        val settings = File(appFiles, "datastore/muse_settings.preferences_pb")
        val directory = File(appFiles, "auto_restore_recovery_test")
        val recovery = AutoBackupDatabaseRecovery.captureDurable(listOf(main), directory, settings)
        main.writeText("new")
        recovery.markCommitted()
        assertFalse(AutoBackupDatabaseRecovery.hasUncommittedRecovery(appFiles))
        val context = mockk<Context>()
        every { context.filesDir } returns appFiles
        every { context.getDatabasePath(any()) } answers { File(databases, firstArg<String>()) }

        AutoBackupDatabaseRecovery.recoverPending(context)

        assertEquals("new", main.readText())
        assertFalse(directory.exists())
    }

    @Test
    fun interruptedCleanupIsNotReplayedAsAnIncompleteRestore() {
        val databases = files.newFolder("databases")
        val appFiles = files.newFolder("files")
        val main = File(databases, "muse.db").apply { writeText("old") }
        val settings = File(appFiles, "datastore/muse_settings.preferences_pb")
        val directory = File(appFiles, "auto_restore_recovery_test")
        val recovery = AutoBackupDatabaseRecovery.captureDurable(listOf(main), directory, settings)
        main.writeText("new")
        recovery.markCommitted()
        val retired = AutoBackupDatabaseRecovery.retire(directory)
        File(retired, "committed").delete()
        assertFalse(AutoBackupDatabaseRecovery.hasUncommittedRecovery(appFiles))
        val context = mockk<Context>()
        every { context.filesDir } returns appFiles
        every { context.getDatabasePath(any()) } answers { File(databases, firstArg<String>()) }

        AutoBackupDatabaseRecovery.recoverPending(context)

        assertEquals("new", main.readText())
        assertFalse(retired.exists())
    }
}
