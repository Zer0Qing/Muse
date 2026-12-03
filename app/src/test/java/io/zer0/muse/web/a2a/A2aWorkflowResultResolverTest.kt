package io.zer0.muse.web.a2a

import io.mockk.coEvery
import io.mockk.mockk
import io.zer0.common.Hashing
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.agentbot.RoutineWorkflowShareSource
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class A2aWorkflowResultResolverTest {
    @Test
    fun generatedFilePreviewRequiresReviewedBytesAndAnAcceptedMediaType() = runBlocking {
        val repository = mockk<AgentBotRepository>()
        val workspace = mockk<WorkspaceManager>()
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1)
        val name = "report.png"
        val request = WorkflowResultRequest("run", name, setOf("image/png"))
        val source = RoutineWorkflowShareSource.File(
            sessionId = "origin",
            targetRef = "outputs/$name",
            fileName = name,
            reviewKey = "approval",
            contentHash = Hashing.sha256Hex(bytes),
            generatedFile = true,
        )
        val mounts = setOf("origin-files")
        var activeMounts = mounts
        var workspaceBytes = bytes
        var revokeAfterRead = false
        coEvery { repository.readRoutineWorkflowShareSource(request.runId, name) } returns source
        coEvery { workspace.sessionMountIds(source.sessionId) } answers { activeMounts }
        coEvery { workspace.readGeneratedFile(source.targetRef, mounts) } answers {
            if (revokeAfterRead) activeMounts = emptySet()
            workspaceBytes
        }
        val resolver = A2aWorkflowResultResolver(repository, workspace)
        val result = requireNotNull(resolver.preview(request)).result
        assertEquals(SharedWorkflowResult(name, file = SharedWorkflowFile(
            "image/png", bytes.size, Base64.getEncoder().encodeToString(bytes),
        )), result)
        assertNull(resolver.preview(request.copy(acceptedOutputModes = setOf("text/plain"))))

        workspaceBytes = bytes.copyOf().apply { this[lastIndex] = 2 }
        assertNull(resolver.preview(request))

        workspaceBytes = bytes
        revokeAfterRead = true
        assertNull(resolver.preview(request))
    }
}
