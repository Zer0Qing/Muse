package io.zer0.muse.tools

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.mockk
import io.zer0.common.Hashing
import io.zer0.muse.data.artifact.ArtifactDao
import io.zer0.muse.data.artifact.ArtifactEntity
import io.zer0.muse.data.artifact.ArtifactRepository
import io.zer0.muse.data.artifact.WORKSPACE_FILE_ARTIFACT_TYPE
import io.zer0.muse.data.artifact.WorkspaceArtifactMove
import io.zer0.muse.data.artifact.WorkspaceFileArtifact
import io.zer0.muse.data.artifact.WorkspaceArtifactReferenceRow
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionEntity
import io.zer0.muse.workspace.WorkspaceManager
import io.zer0.muse.workspace.WorkspaceMount
import io.zer0.muse.workspace.artifactMoveIdentity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WorkspaceDocumentToolTest {
    @Test
    fun generatedChartIsLinkedToTheMessageAndLibraryWithoutReplacingFiles() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        try {
            db.sessionDao().insert(SessionEntity(id = "session", title = "Report", createdAt = 1, updatedAt = 1))
            val artifacts = ArtifactRepository(db.artifactDao())
            val workspace = WorkspaceManager(context, artifacts)
            val registry = ToolRegistry(context)
            WorkspaceToolsRegistrar(registry, workspace, artifacts)
            val execution = ToolExecutionContext("chat", "", sessionId = "session", messageId = "reply")
            val input = mapOf(
                "path" to "reports/activity.svg",
                "title" to "Activity",
                "table" to """{"columns":["Day","Hours"],"rows":[["Monday",3]]}""",
            )

            assertFalse(registry.execute(WorkspaceDocumentTool.NAME, input, execution).isError)
            val card = artifacts.getByMessage("reply").single()
            val reference = requireNotNull(WorkspaceFileArtifact.decode(card.content))
            assertEquals(WORKSPACE_FILE_ARTIFACT_TYPE, card.type)
            assertEquals("reports/activity.svg", reference.path)
            assertEquals(card.id, artifacts.observeLibraryPage("", "CHART", 1).first().single().artifact.id)
            val original = workspace.readPreviewBytes(reference.path, maxBytes = 64 * 1024)?.decodeToString()
            assertNotNull(original)
            assertEquals(Hashing.sha256Hex(requireNotNull(original)), reference.contentSha256)

            val replacement = input + ("title" to "Updated chart")
            assertTrue(registry.execute(WorkspaceDocumentTool.NAME, replacement, execution).isError)
            assertEquals(original, workspace.readPreviewBytes(reference.path, maxBytes = 64 * 1024)?.decodeToString())
            assertEquals(card.id, artifacts.getByMessage("reply").single().id)

            assertEquals(WorkspaceManager.OpResult.Success, workspace.writeFile("reports/existing.svg", "already here"))
            assertTrue(workspace.move(reference.path, "reports/existing.svg") is WorkspaceManager.OpResult.Error)
            assertEquals(reference, WorkspaceFileArtifact.decode(artifacts.getByMessage("reply").single().content))
            assertEquals(WorkspaceManager.OpResult.Success, workspace.move("reports", "published"))
            assertEquals(WorkspaceManager.OpResult.Success, workspace.move("published/activity.svg", "published/chart.svg"))
            val movedCard = artifacts.getByMessage("reply").single()
            val moved = requireNotNull(WorkspaceFileArtifact.decode(movedCard.content))
            assertEquals(card.id, movedCard.id)
            assertEquals(card.title, movedCard.title)
            assertEquals("published/chart.svg", moved.path)
            assertEquals("chart.svg", moved.fileName)
            assertEquals(original, workspace.readPreviewBytes(moved.path, maxBytes = 64 * 1024)?.decodeToString())
            assertNull(workspace.readPreviewBytes(reference.path, maxBytes = 64 * 1024))
        } finally {
            db.close()
        }
    }

    @Test
    fun moveUpdatesOnlyReferencesInsideTheMovedDirectoryAndOnTheSameMount() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        try {
            db.sessionDao().insert(SessionEntity(id = "session", title = "Report", createdAt = 1, updatedAt = 1))
            val repository = ArtifactRepository(db.artifactDao())
            val workspace = WorkspaceManager(context, repository)
            val paths = mapOf("nested" to "main:/reports/inner/a.pdf", "samePrefix" to "reports-archive/a.pdf", "otherMount" to "external:/reports/a.pdf")
            paths.forEach { (id, path) ->
                val file = WorkspaceFileArtifact(path, "a.pdf", "application/pdf", 1)
                repository.upsert(ArtifactEntity(id, "session", "reply", id, WORKSPACE_FILE_ARTIFACT_TYPE, file.encode()))
            }
            assertEquals(WorkspaceManager.OpResult.Success, workspace.writeFile("reports/inner/a.pdf", "x"))
            assertEquals(WorkspaceManager.OpResult.Success, workspace.move("reports", "new"))

            val references = repository.getByMessage("reply").associate { it.id to WorkspaceFileArtifact.decode(it.content)?.path }
            assertEquals(paths + ("nested" to "new/inner/a.pdf"), references)
        } finally {
            db.close()
        }
    }

    @Test
    fun moveRestoresTheOriginalFileWhenReferenceUpdateFails() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val reference = WorkspaceFileArtifact("original.pdf", "original.pdf", "application/pdf", 4)
        val dao = mockk<ArtifactDao>()
        coEvery { dao.listWorkspaceArtifactReferences() } returns listOf(WorkspaceArtifactReferenceRow("card", reference.encode()))
        coEvery { dao.listPendingWorkspaceArtifactReferences() } returns emptyList()
        val workspace = WorkspaceManager(context, ArtifactRepository(dao))
        var databaseWrites = 0
        coEvery { dao.updateWorkspaceArtifactReferences(any(), any()) } coAnswers {
            databaseWrites++
            if (databaseWrites == 2) throw IOException("write failed after moving the file")
        }
        assertEquals(WorkspaceManager.OpResult.Success, workspace.writeFile(reference.path, "body"))

        val moved = workspace.move(reference.path, "renamed.pdf")

        assertTrue(moved is WorkspaceManager.OpResult.Error)
        assertEquals(3, databaseWrites)
        assertEquals("body", workspace.readPreviewBytes(reference.path, maxBytes = 4)?.decodeToString())
        assertNull(workspace.readPreviewBytes("renamed.pdf", maxBytes = 4))
    }

    @Test
    fun interruptedMovesRecoverOnlyReferencesWithMatchingFileContents() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        try {
            db.sessionDao().insert(SessionEntity(id = "session", title = "Report", createdAt = 1, updatedAt = 1))
            val repository = ArtifactRepository(db.artifactDao())
            val disk = WorkspaceManager(context)
            val mount = requireNotNull(disk.findMount(WorkspaceMount.MAIN_ID)).artifactMoveIdentity()
            val hash = Hashing.sha256Hex("body")
            val moved = WorkspaceArtifactMove("drafts", "published", "published/report.pdf", mount, hash)
            val stayed = WorkspaceArtifactMove("draft.pdf", "ready.pdf", "ready.pdf", mount, hash)
            val replaced = WorkspaceArtifactMove("old.pdf", "new.pdf", "new.pdf", mount, hash)
            val wrongMount = WorkspaceArtifactMove("other.pdf", "uploaded.pdf", "uploaded.pdf", "another-mount", hash)
            val wrongPath = WorkspaceArtifactMove("unverified.pdf", "other-target.pdf", "uploaded.pdf", mount, hash)
            val records = mapOf(
                "moved" to WorkspaceFileArtifact("drafts/report.pdf", "report.pdf", "application/pdf", 4, moved),
                "stayed" to WorkspaceFileArtifact("draft.pdf", "draft.pdf", "application/pdf", 4, stayed),
                "replaced" to WorkspaceFileArtifact("old.pdf", "old.pdf", "application/pdf", 4, replaced),
                "wrongMount" to WorkspaceFileArtifact("other.pdf", "other.pdf", "application/pdf", 4, wrongMount),
                "wrongPath" to WorkspaceFileArtifact("unverified.pdf", "unverified.pdf", "application/pdf", 4, wrongPath),
            )
            records.forEach { (id, file) ->
                repository.upsert(ArtifactEntity(id, "session", "reply", id, WORKSPACE_FILE_ARTIFACT_TYPE, file.encode()))
            }
            assertEquals(WorkspaceManager.OpResult.Success, disk.writeFile("drafts/report.pdf", "body"))
            assertEquals(WorkspaceManager.OpResult.Success, disk.move("drafts", "published"))
            assertEquals(WorkspaceManager.OpResult.Success, disk.writeFile("draft.pdf", "body"))
            assertEquals(WorkspaceManager.OpResult.Success, disk.writeFile("new.pdf", "fake"))
            assertEquals(WorkspaceManager.OpResult.Success, disk.writeFile("uploaded.pdf", "body"))
            assertEquals(WorkspaceManager.OpResult.Success, disk.writeFile("other-target.pdf", "body"))

            val restarted = WorkspaceManager(context, repository)
            restarted.recoverFileReferences()
            restarted.recoverFileReferences()

            val recovered = repository.getByMessage("reply").associate { it.id to WorkspaceFileArtifact.decode(it.content) }
            assertEquals(records + mapOf(
                "moved" to records.getValue("moved").copy(path = "published/report.pdf", pendingMove = null),
                "stayed" to records.getValue("stayed").copy(pendingMove = null),
            ), recovered)
        } finally {
            db.close()
        }
    }

    @Test
    fun relinkingAnExternallyMovedFileChecksTheOriginalCardAndSessionScope() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        try {
            val session = "relink-session"
            db.sessionDao().insert(SessionEntity(id = session, title = "Report", createdAt = 1, updatedAt = 1))
            val repository = ArtifactRepository(db.artifactDao())
            val workspace = WorkspaceManager(context, repository)
            val disk = WorkspaceManager(context)
            val original = WorkspaceFileArtifact("report.pdf", "report.pdf", "application/pdf", 4, contentSha256 = Hashing.sha256Hex("body"))
            val card = ArtifactEntity("card", session, "reply", "Original report", WORKSPACE_FILE_ARTIFACT_TYPE, original.encode())
            repository.upsert(card)
            assertEquals(WorkspaceManager.OpResult.Success, disk.writeFile(original.path, "body"))
            assertTrue(workspace.isArtifactFileAvailable(original, session))
            assertEquals(WorkspaceManager.OpResult.Success, disk.move(original.path, "renamed.pdf"))
            assertFalse(workspace.isArtifactFileAvailable(original, session))
            assertEquals(WorkspaceManager.OpResult.Success, disk.writeFile(original.path, "fake"))
            assertFalse(workspace.isArtifactFileAvailable(original, session))

            assertEquals(WorkspaceManager.RelinkArtifactResult.DIFFERENT_FILE, workspace.relinkArtifactFile(card.id, card.content, original.path))
            assertTrue(workspace.replaceSessionMountScope(session, emptySet()))
            assertEquals(WorkspaceManager.RelinkArtifactResult.FILE_UNAVAILABLE, workspace.relinkArtifactFile(card.id, card.content, "renamed.pdf"))
            assertEquals(card, repository.getById(card.id))

            assertTrue(workspace.replaceSessionMountScope(session, setOf(WorkspaceMount.MAIN_ID)))
            assertEquals(WorkspaceManager.RelinkArtifactResult.SAVED, workspace.relinkArtifactFile(card.id, card.content, "renamed.pdf"))
            assertEquals(WorkspaceManager.RelinkArtifactResult.RECORD_CHANGED, workspace.relinkArtifactFile(card.id, card.content, original.path))
            val saved = repository.getByMessage(card.messageId).single()
            val reference = requireNotNull(WorkspaceFileArtifact.decode(saved.content))
            assertEquals(card.id, saved.id)
            assertEquals(card.sessionId, saved.sessionId)
            assertEquals(card.title, saved.title)
            assertEquals(original.copy(path = "renamed.pdf", fileName = "renamed.pdf"), reference)
            assertTrue(workspace.isArtifactFileAvailable(reference, session))
        } finally {
            db.close()
        }
    }

    @Test
    fun legacyCardCanRelinkAnExplicitlyChosenFileOfTheSameSizeAndExtension() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        try {
            val session = "legacy-session"
            db.sessionDao().insert(SessionEntity(id = session, title = "Report", createdAt = 1, updatedAt = 1))
            val repository = ArtifactRepository(db.artifactDao())
            val workspace = WorkspaceManager(context, repository)
            val original = WorkspaceFileArtifact("old.pdf", "old.pdf", "application/pdf", 4)
            val card = ArtifactEntity("card", session, "reply", "Old report", WORKSPACE_FILE_ARTIFACT_TYPE, original.encode())
            repository.upsert(card)
            assertEquals(WorkspaceManager.OpResult.Success, workspace.writeFile("final.txt", "body"))
            assertEquals(WorkspaceManager.OpResult.Success, workspace.writeFile("final.pdf", "incorrect size"))
            assertEquals(WorkspaceManager.RelinkArtifactResult.DIFFERENT_FILE, workspace.relinkArtifactFile(card.id, card.content, "final.txt"))
            assertEquals(WorkspaceManager.RelinkArtifactResult.DIFFERENT_FILE, workspace.relinkArtifactFile(card.id, card.content, "final.pdf"))

            assertEquals(WorkspaceManager.OpResult.Success, workspace.writeFile("final.pdf", "body"))
            assertEquals(WorkspaceManager.RelinkArtifactResult.SAVED, workspace.relinkArtifactFile(card.id, card.content, "final.pdf"))
            val saved = requireNotNull(repository.getById(card.id))
            val reference = requireNotNull(WorkspaceFileArtifact.decode(saved.content))
            assertEquals("final.pdf", reference.path)
            assertEquals(Hashing.sha256Hex("body"), reference.contentSha256)
        } finally {
            db.close()
        }
    }

    @Test
    fun reviewedDocumentIsStagedWithoutWritingTheDestinationAndSensitiveFieldsAreRejected() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val artifacts = ArtifactRepository(mockk<ArtifactDao>())
        val workspace = WorkspaceManager(context)
        val path = "task-documents/review.xlsx"
        var captured: ByteArray? = null
        val execution = ToolExecutionContext(
            "main", "", sessionId = "review", resourceScope = path, stepId = "tool-step",
            stageWorkspaceGeneratedFile = { step, target, _, bytes ->
                assertEquals("tool-step", step)
                assertEquals(path, target)
                captured = bytes
                "cand-1"
            },
        )
        val blocked = mapOf("path" to path, "table" to """{"columns":["Password"],"rows":[["example-private-value"]]}""")
        assertTrue(WorkspaceDocumentTool.execute(blocked, execution, workspace, artifacts).isError)
        assertNull(captured)

        val table = mapOf("path" to path, "table" to """{"columns":["Hours"],"rows":[[3]]}""")
        assertFalse(WorkspaceDocumentTool.execute(table, execution, workspace, artifacts).isError)
        assertTrue(requireNotNull(captured).take(2).toByteArray().contentEquals(byteArrayOf(0x50, 0x4b)))
        assertNull(workspace.readGeneratedFile(path, scope = null))
    }

    @Test
    fun documentCreationRespectsAnEmptySessionScopeAndReviewedSteps() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        try {
            val artifacts = ArtifactRepository(db.artifactDao())
            val workspace = WorkspaceManager(context)
            val execution = ToolExecutionContext("chat", "", sessionId = "limited", messageId = "reply")
            val input = mapOf("path" to "report.docx", "content" to "Report")
            assertTrue(workspace.replaceSessionMountScope("limited", emptySet()))
            assertTrue(WorkspaceDocumentTool.execute(input, execution, workspace, artifacts).isError)
            val staged = execution.copy(stageWorkspaceArtifact = { _, _, _, _ -> error("Binary content must not bypass text review") })
            assertTrue(WorkspaceDocumentTool.execute(input, staged, workspace, artifacts).isError)
            assertNull(workspace.readPreviewBytes("report.docx", maxBytes = 64 * 1024))
            assertTrue(artifacts.getByMessage("reply").isEmpty())
        } finally {
            db.close()
        }
    }
}
