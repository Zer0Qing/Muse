package io.zer0.muse.data.card

import io.zer0.muse.backup.BackupBinaryFiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChecklistStateStoreTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun restoresStateAndSharesItBetweenChatAndSpace() = runBlocking {
        val dir = files.newFolder()
        val store = ChecklistStateStore(dir)
        val fromChat = requireNotNull(ChecklistStateStore.ownerId("message-1", null))
        val fromSpace = requireNotNull(ChecklistStateStore.ownerId("pinned-1", "message-1"))
        assertEquals(emptySet<String>(), store.observe(fromChat).first())
        assertTrue(store.setChecked(fromChat, "first", true))
        assertTrue(store.setChecked(fromSpace, "second", true))
        assertTrue(store.setChecked(fromChat, "first", false))
        assertEquals(setOf("second"), ChecklistStateStore(dir).observe(fromSpace).first())
        assertEquals(emptySet<String>(), store.observe("another-card").first())
        assertFalse(store.setChecked(fromSpace, "../other", true))
    }

    @Test
    fun watchingViewReceivesProgressUpdates() = runBlocking {
        val store = ChecklistStateStore(files.newFolder())
        val watching = CompletableDeferred<Unit>()
        val next = async {
            withTimeout(5_000) {
                store.observe("card").onEach { watching.complete(Unit) }.first { it?.contains("one") == true }
            }
        }
        withTimeout(5_000) { watching.await() }
        assertTrue(store.setChecked("card", "one", true))
        assertEquals(setOf("one"), next.await())
    }

    @Test
    fun progressFilesAreIncludedInBackupAndCanBeRestored() = runBlocking {
        val src = files.newFolder()
        val dst = files.newFolder()
        assertTrue(ChecklistStateStore(src).setChecked("card", "one", true))
        val backup = BackupBinaryFiles.read(src).asBase64Map()
        assertEquals(1, backup.size)
        assertEquals(1, BackupBinaryFiles.restore(backup, dst).writtenFiles)
        assertEquals(setOf("one"), ChecklistStateStore(dst).read("card"))
    }
}
