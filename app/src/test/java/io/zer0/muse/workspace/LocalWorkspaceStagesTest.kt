package io.zer0.muse.workspace

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class LocalWorkspaceStagesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun store(records: File): LocalWorkspaceStages = LocalWorkspaceStages(records, ConcurrentHashMap.newKeySet())

    private fun writePartial(stage: Path): Path =
        Files.createDirectory(stage.resolve(LocalWorkspaceStages.CONTENT)).resolve("partial.txt").also {
            it.toFile().writeText("partial")
        }

    @Test
    fun `first workspace listing after a restart reclaims a recorded stage`() = runTest {
        val root = temporary.newFolder("workspace").toPath().toRealPath()
        val records = temporary.newFolder("records")
        val running = store(records)
        val stage = running.begin(root, root, LocalWorkspaceStages.ContentType.DIRECTORY)
        val partial = writePartial(stage.directory)
        val userFolder = Files.createDirectory(root.resolve(".muse-copy-ordinary"))

        assertEquals(listOf(userFolder.fileName.toString()), LocalWorkspaceFs(root.toFile(), running).list("").map { it.name })
        assertTrue(Files.exists(partial))

        val reopened = LocalWorkspaceFs(root.toFile(), store(records))
        assertEquals(listOf(userFolder.fileName.toString()), reopened.list("").map { it.name })
        assertFalse(Files.exists(stage.directory))
        assertFalse(stage.record.exists())
    }

    @Test
    fun `recovery after publication keeps published files`() {
        val root = temporary.newFolder("workspace").toPath().toRealPath()
        val records = temporary.newFolder("records")
        val stage = store(records).begin(root, root, LocalWorkspaceStages.ContentType.DIRECTORY)
        val content = writePartial(stage.directory).parent
        val published = Files.move(content, root.resolve("published"))

        store(records).recover(root) {}

        assertEquals("partial", published.resolve("partial.txt").toFile().readText())
        assertFalse(Files.exists(stage.directory))
        assertFalse(stage.record.exists())
    }

    @Test
    fun `recovery drops an interrupted file write and preserves its destination`() = runTest {
        val root = temporary.newFolder("workspace").toPath().toRealPath()
        val records = temporary.newFolder("records")
        val original = root.resolve("report.txt").toFile().apply { writeText("previous") }
        val stage = store(records).begin(root, root, LocalWorkspaceStages.ContentType.FILE)
        stage.content.toFile().writeText("partial")
        val reopened = LocalWorkspaceFs(root.toFile(), store(records))

        assertEquals(listOf("report.txt"), reopened.list("").map { it.name })
        assertEquals("previous", original.readText())
        assertFalse(Files.exists(stage.directory))
        assertFalse(stage.record.exists())

        assertEquals(5L, reopened.writeStream("report.txt", "retry".byteInputStream(), maxBytes = 100))
        assertEquals("retry", original.readText())
        assertTrue(records.list().orEmpty().isEmpty())
    }

    @Test
    fun `unverified owner and other roots keep their files and records`() {
        val root = temporary.newFolder("workspace").toPath().toRealPath()
        val other = temporary.newFolder("other").toPath().toRealPath()
        val records = temporary.newFolder("records")
        val stage = store(records).begin(root, root, LocalWorkspaceStages.ContentType.DIRECTORY)
        val partial = writePartial(stage.directory)
        val restarted = store(records)

        restarted.recover(other) {}
        assertTrue(Files.exists(partial))
        stage.directory.resolve(".owner").toFile().writeText("different marker")
        restarted.recover(root) {}

        assertTrue(Files.exists(partial))
        assertTrue(stage.record.exists())
    }

    @Test
    fun `an empty original stage is reclaimed after its marker was removed`() {
        val root = temporary.newFolder("workspace").toPath().toRealPath()
        val records = temporary.newFolder("records")
        val stage = store(records).begin(root, root, LocalWorkspaceStages.ContentType.DIRECTORY)
        assumeTrue(stage.fileKey != null)
        Files.delete(stage.directory.resolve(".owner"))

        store(records).recover(root) {}

        assertFalse(Files.exists(stage.directory))
        assertFalse(stage.record.exists())
    }
}
