package io.zer0.muse.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SafWorkspaceStagesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val stagedFile = SafStageDocument("stage-uri", "Muse-stage-file", directory = false)
    private val stagedDirectory = SafStageDocument("directory-uri", "Muse-stage-folder", directory = true)
    private val original = SafStageDocument("original-uri", "report.txt", directory = false)

    private class Access(vararg initial: SafStageDocument) : SafStageAccess {
        val documents = initial.toMutableList()
        val deleted = mutableListOf<SafStageDocument>()
        var writable = true
        var listAvailable = true
        var revokeAfterListing = false

        override fun canWrite() = writable

        override fun children(parent: String): List<SafStageDocument>? {
            if (parent != "parent" || !listAvailable) return null
            if (revokeAfterListing) writable = false
            return documents.toList()
        }

        override fun delete(document: SafStageDocument): Boolean {
            if (!writable || !documents.remove(document)) return false
            deleted += document
            return true
        }
    }

    private fun store(records: File) = SafWorkspaceStages(records, mutableSetOf())

    @Test
    fun `restart cleans an interrupted file and directory under the original parent`() {
        val records = temporary.newFolder("records")
        val writing = store(records)
        val file = writing.begin("tree", "parent", stagedFile)
        val directory = writing.begin("tree", "parent", stagedDirectory)
        val access = Access(stagedFile, stagedDirectory, original)

        writing.recover("tree", access) {}
        assertTrue(access.deleted.isEmpty())

        store(records).recover("tree", access) {}

        assertEquals(setOf(stagedFile, stagedDirectory), access.deleted.toSet())
        assertEquals(listOf(original), access.documents)
        assertFalse(file.record.exists())
        assertFalse(directory.record.exists())
    }

    @Test
    fun `an interrupted publication preserves all candidates even when the stage is still named`() {
        val records = temporary.newFolder("records")
        val writing = store(records)
        val stage = writing.begin("tree", "parent", stagedFile)
        writing.setPhase(stage, SafWorkspaceStages.Phase.PUBLISHING)
        val access = Access(stagedFile, original)

        store(records).recover("tree", access) {}

        assertTrue(access.deleted.isEmpty())
        assertTrue(stage.record.exists())
    }

    @Test
    fun `completed fallback cleanup removes the staged copy and keeps the published directory`() {
        val records = temporary.newFolder("records")
        val writing = store(records)
        val stage = writing.begin("tree", "parent", stagedDirectory)
        writing.setPhase(stage, SafWorkspaceStages.Phase.DISPOSABLE)
        val published = stagedDirectory.copy(uri = "published-directory", name = "published")
        val access = Access(stagedDirectory, published)

        store(records).recover("tree", access) {}

        assertEquals(listOf(stagedDirectory), access.deleted)
        assertEquals(listOf(published), access.documents)
        assertFalse(stage.record.exists())
    }

    @Test
    fun `a matching name alone or reused document ID never selects a deletion`() {
        val records = temporary.newFolder("records")
        val stage = store(records).begin("tree", "parent", stagedFile)
        val sameName = Access(stagedFile.copy(uri = "replacement-uri"))
        val reusedId = Access(stagedFile.copy(name = "published.txt"))

        store(records).recover("tree", sameName) {}
        store(records).recover("tree", reusedId) {}

        assertTrue(sameName.deleted.isEmpty())
        assertTrue(reusedId.deleted.isEmpty())
        assertTrue(stage.record.exists())
    }

    @Test
    fun `different tree incomplete listing and revoked grants leave recovery pending`() {
        val records = temporary.newFolder("records")
        val stage = store(records).begin("tree", "parent", stagedFile)
        val access = Access(stagedFile)
        val restarted = store(records)

        restarted.recover("another-tree", access) {}
        access.listAvailable = false
        restarted.recover("tree", access) {}
        access.listAvailable = true
        access.revokeAfterListing = true
        restarted.recover("tree", access) {}

        assertTrue(access.deleted.isEmpty())
        assertTrue(stage.record.exists())

        access.writable = true
        access.revokeAfterListing = false
        restarted.recover("tree", access) {}
        assertEquals(listOf(stagedFile), access.deleted)
        assertFalse(stage.record.exists())
    }
}
