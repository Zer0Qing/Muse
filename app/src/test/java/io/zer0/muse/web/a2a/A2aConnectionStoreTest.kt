package io.zer0.muse.web.a2a

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.mockk.coEvery
import io.mockk.mockk
import io.zer0.muse.data.SecureKeyCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class A2aConnectionStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun interruptedWorkflowApprovalKeepsItsReceiptAndDoesNotDispatchAgain() = runBlocking {
        val file = File(temp.root, "workflow-approval-restart.preferences_pb")
        val scope = "test-scope"
        val owner = "test-owner"
        val action = PhoneTaskAction.RunWorkflow("routine-fixture", "Input stays encrypted")
        var taskId = ""
        var approved: A2aPhoneTask? = null
        withStore(file, now = { 1_000L }) { store ->
            assertTrue(store.register(A2aConnection(owner, scope, "Laptop", 1_000L, 10_000L)))
            assertTrue(store.setPhoneTaskAccess(owner, scope, enabled = true, access = PhoneTaskAccess.WORKFLOW_RUN))
            taskId = store.phoneTasks.submit(owner, scope, "message-one", action).id
            val task = store.phoneTasks.pending(scope).first().single()
            approved = task
            assertEquals(action.input, store.phoneTasks.readRoutineInput(task))
            val result = runCatching {
                store.phoneTasks.approveWorkflow(task, scope) { error("Interrupted before the workflow commit") }
            }
            assertTrue(result.isFailure)
        }
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(action.input))
        withStore(file, now = { 2_000L }) { store ->
            assertEquals(taskId, store.phoneTasks.submit(owner, scope, "message-one", action).id)
            assertEquals(A2aTaskState.FAILED, store.phoneTasks.get(owner, scope, taskId)?.state)
            assertNull(store.phoneTasks.approveWorkflow(requireNotNull(approved), scope) {
                error("An interrupted approval must not dispatch a new workflow")
            })
            assertTrue(store.phoneTasks.pending(scope).first().isEmpty())
        }
    }

    @Test
    fun workflowResultRequiresItsOwnGrantAndIsReadableOnlyByTheOriginatingConnection() = runBlocking {
        val file = File(temp.root, "workflow-results.preferences_pb")
        val signingScope = "signing-scope"
        val owner = "connection-owner"
        val stranger = "another-connection"
        val runId = "2b9be4f4-77e0-4949-939b-47f3c9918001"
        val result = SharedWorkflowResult("notes.txt", "Approved fixture result")
        var taskId = ""
        withStore(file, now = { 1_000L }, cipher = FixtureCipher) { store ->
            assertTrue(store.register(A2aConnection(owner, signingScope, "Laptop", 1_000L, 10_000L)))
            assertTrue(store.register(A2aConnection(stranger, signingScope, "Desktop", 1_000L, 10_000L)))
            assertTrue(store.setPhoneTaskAccess(owner, signingScope, enabled = true))
            val endpoint = A2aRpcEndpoint(mockk(relaxed = true), store.phoneTasks, supportsWorkflowResults = true)
            fun send(fileName: String) = """
                {"jsonrpc":"2.0","id":1,"method":"SendMessage","params":{"message":{
                  "messageId":"share-id","role":"ROLE_USER","parts":[{"text":"Share the chosen result"}],
                  "metadata":{"$PHONE_TASK_EXTENSION":{"action":"share_workflow_result","runId":"$runId","fileName":"$fileName"}}
                }}}
            """.trimIndent()
            val withoutGrant = requireNotNull(endpoint.handle(send(result.name), owner, "1.0", this, signingScope, phoneExtension = true))
            assertEquals(A2aErrors.UNSUPPORTED_OPERATION.toString(), withoutGrant.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
            assertTrue(store.setPhoneTaskAccess(owner, signingScope, enabled = true, access = PhoneTaskAccess.WORKFLOW_RESULT))
            val noOptIn = requireNotNull(endpoint.handle(send(result.name), owner, "1.0", this, signingScope))
            assertEquals(A2aErrors.EXTENSION_REQUIRED.toString(), noOptIn.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
            val withPath = requireNotNull(endpoint.handle(send("../notes.txt"), owner, "1.0", this, signingScope, phoneExtension = true))
            assertEquals(A2aErrors.INVALID_PARAMS.toString(), withPath.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
            val pendingResponse = requireNotNull(endpoint.handle(send(result.name), owner, "1.0", this, signingScope, phoneExtension = true))
            taskId = pendingResponse.getValue("result").jsonObject.getValue("task").jsonObject.getValue("id").jsonPrimitive.content
            val pending = store.phoneTasks.pending(signingScope).first().single()
            assertEquals(taskId, pending.id)
            assertEquals(result.name, pending.shareRequest?.fileName)
            assertTrue(store.phoneTasks.get(owner, signingScope, taskId, includeSharedResult = true)?.artifacts.orEmpty().isEmpty())
            assertFalse(store.phoneTasks.shareResult(pending, signingScope, result) { false })
            assertTrue(store.phoneTasks.shareResult(pending, signingScope, result) { true })
            assertFalse(store.phoneTasks.shareResult(pending, signingScope, result.copy(text = "Duplicate")) { true })
            assertTrue(store.phoneTasks.get(owner, signingScope, taskId)?.artifacts.orEmpty().isEmpty())
            assertNull(store.phoneTasks.get(stranger, signingScope, taskId, includeSharedResult = true))
        }
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(result.text))

        withStore(file, now = { 2_000L }, cipher = FixtureCipher) { store ->
            val handler = mockk<A2aHandler>()
            coEvery { handler.listTasks(owner, any()) } returns A2aTaskPage(emptyList(), 0, null)
            val endpoint = A2aRpcEndpoint(handler, store.phoneTasks, supportsWorkflowResults = true)
            suspend fun rpc(method: String, params: String, extension: Boolean) = requireNotNull(endpoint.handle(
                """{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""",
                owner, "1.0", this, signingScope, extension,
            )).getValue("result").jsonObject
            val query = """{"id":"$taskId"}"""
            assertFalse("artifacts" in rpc("GetTask", query, extension = false))
            val approved = rpc("GetTask", query, extension = true)
            val artifact = approved.getValue("artifacts").jsonArray.single().jsonObject
            assertEquals(result.name, artifact.getValue("name").jsonPrimitive.content)
            assertEquals(result.text, artifact.getValue("parts").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)
            val listed = rpc("ListTasks", """{"includeArtifacts":true}""", extension = true)
            assertFalse("artifacts" in listed.getValue("tasks").jsonArray.single().jsonObject)

            assertTrue(store.setPhoneTaskAccess(owner, signingScope, enabled = false, access = PhoneTaskAccess.WORKFLOW_RESULT))
            assertFalse("artifacts" in rpc("GetTask", query, extension = true))
            assertTrue(store.setPhoneTaskAccess(owner, signingScope, enabled = true, access = PhoneTaskAccess.WORKFLOW_RESULT))
            assertFalse("artifacts" in rpc("GetTask", query, extension = true))
            assertTrue(store.phoneTasks.submit(owner, signingScope, "app-request", "example.app").id.startsWith(PHONE_TASK_ID_PREFIX))
            store.revoke(owner)
            assertNull(store.phoneTasks.get(owner, signingScope, taskId, includeSharedResult = true))
        }
    }

    @Test
    fun approvedFileIsReturnedAsRawBytesOnlyToItsConnectionAfterRestart() = runBlocking {
        val preferences = File(temp.root, "file-result.preferences_pb")
        val snapshots = File(temp.root, "file-results")
        val scope = "test-scope"
        val owner = "laptop"
        val stranger = "desktop"
        val result = SharedWorkflowResult("sample.png", file = SharedWorkflowFile("image/png", 4, "AQIDBA=="))
        var taskId = ""
        withStore(preferences, now = { 1_000L }, snapshots = snapshots) { store ->
            assertTrue(store.register(A2aConnection(owner, scope, "Laptop", 1_000L, 10_000L)))
            assertTrue(store.register(A2aConnection(stranger, scope, "Desktop", 1_000L, 10_000L)))
            assertTrue(store.setPhoneTaskAccess(owner, scope, enabled = true, access = PhoneTaskAccess.WORKFLOW_RESULT))
            val endpoint = A2aRpcEndpoint(mockk(relaxed = true), store.phoneTasks, supportsWorkflowResults = true)
            val send = """
                {"jsonrpc":"2.0","id":1,"method":"SendMessage","params":{
                  "configuration":{"acceptedOutputModes":["IMAGE/PNG","image/unused"]},
                  "message":{"messageId":"file-request","role":"ROLE_USER","parts":[{"text":"Share the approved file"}],
                  "metadata":{"$PHONE_TASK_EXTENSION":{"action":"share_workflow_result",
                    "runId":"2b9be4f4-77e0-4949-939b-47f3c9918001","fileName":"sample.png"}}}}}
            """.trimIndent()
            val accepted = requireNotNull(endpoint.handle(send, owner, "1.0", this, scope, phoneExtension = true))
            taskId = accepted.getValue("result").jsonObject.getValue("task").jsonObject.getValue("id").jsonPrimitive.content
            val pending = store.phoneTasks.pending(scope).first().single()
            assertEquals(setOf("image/png"), pending.shareRequest?.acceptedOutputModes)
            assertTrue(store.phoneTasks.get(owner, scope, taskId, includeSharedResult = true)?.artifacts.orEmpty().isEmpty())
            assertFalse(store.phoneTasks.shareResult(pending, scope, SharedWorkflowResult(result.name, "text")) { true })
            assertTrue(store.phoneTasks.shareResult(pending, scope, result) { true })
            assertEquals("enc", requireNotNull(snapshots.listFiles()).single().extension)
        }
        val payload = requireNotNull(result.file).base64
        assertFalse(preferences.readBytes().toString(Charsets.ISO_8859_1).contains(payload))
        assertFalse(requireNotNull(snapshots.listFiles()).single().readText().contains(payload))

        withStore(preferences, now = { 2_000L }, snapshots = snapshots) { store ->
            val endpoint = A2aRpcEndpoint(mockk(relaxed = true), store.phoneTasks, supportsWorkflowResults = true)
            suspend fun getTask(extension: Boolean) = requireNotNull(endpoint.handle(
                """{"jsonrpc":"2.0","id":1,"method":"GetTask","params":{"id":"$taskId"}}""",
                owner, "1.0", this, scope, extension,
            )).getValue("result").jsonObject
            assertNull(store.phoneTasks.get(stranger, scope, taskId, includeSharedResult = true))
            assertFalse("artifacts" in getTask(extension = false))
            val artifact = getTask(extension = true).getValue("artifacts").jsonArray.single().jsonObject
            val part = artifact.getValue("parts").jsonArray.single().jsonObject
            assertEquals(setOf("raw", "filename", "mediaType"), part.keys)
            assertEquals(payload, part.getValue("raw").jsonPrimitive.content)
            assertEquals(result.name, part.getValue("filename").jsonPrimitive.content)
            assertEquals(result.mediaType, part.getValue("mediaType").jsonPrimitive.content)
            assertTrue(store.setPhoneTaskAccess(owner, scope, enabled = false, access = PhoneTaskAccess.WORKFLOW_RESULT))
            assertTrue(requireNotNull(snapshots.listFiles()).isEmpty())
            assertTrue(store.setPhoneTaskAccess(owner, scope, enabled = true, access = PhoneTaskAccess.WORKFLOW_RESULT))
            assertFalse("artifacts" in getTask(extension = true))
        }
    }

    @Test
    fun revokingSharingWhileFileDecryptsDoesNotReleaseTheFile() = runBlocking {
        val decrypting = CompletableDeferred<Unit>()
        val finishRead = CompletableDeferred<Unit>()
        val cipher = object : SecureKeyCipher {
            override suspend fun encrypt(plain: String) = FixtureCipher.encrypt(plain)
            override suspend fun decrypt(stored: String): String {
                decrypting.complete(Unit)
                finishRead.await()
                return FixtureCipher.decrypt(stored)
            }
        }
        val preferences = File(temp.root, "revocation.preferences_pb")
        val snapshots = File(temp.root, "revocation-results")
        val scope = "test-scope"
        val owner = "laptop"
        withStore(preferences, now = { 1_000L }, cipher = cipher, snapshots = snapshots) { store ->
            assertTrue(store.register(A2aConnection(owner, scope, "Laptop", 1_000L, 10_000L)))
            assertTrue(store.setPhoneTaskAccess(owner, scope, enabled = true, access = PhoneTaskAccess.WORKFLOW_RESULT))
            val request = WorkflowResultRequest("2b9be4f4-77e0-4949-939b-47f3c9918001", "sample.png")
            val receipt = store.phoneTasks.submit(owner, scope, "file", PhoneTaskAction.ShareResult(request))
            val pending = store.phoneTasks.pending(scope).first().single()
            val result = SharedWorkflowResult("sample.png", file = SharedWorkflowFile("image/png", 4, "AQIDBA=="))
            assertTrue(store.phoneTasks.shareResult(pending, scope, result) { true })
            val reading = async { store.phoneTasks.get(owner, scope, receipt.id, includeSharedResult = true) }
            try {
                kotlinx.coroutines.withTimeout(5_000L) { decrypting.await() }
                assertTrue(store.setPhoneTaskAccess(owner, scope, enabled = false, access = PhoneTaskAccess.WORKFLOW_RESULT))
            } finally {
                finishRead.complete(Unit)
            }
            assertTrue(requireNotNull(reading.await()).artifacts.isEmpty())
        }
    }

    @Test
    fun `reload keeps active connections and does not resurrect revoked or expired credentials`() = runBlocking {
        val file = File(temp.root, "connections.preferences_pb")
        val signingScope = "active-key"
        var time = 1_000L
        val revoked = A2aConnection("revoked", signingScope, "Laptop", time, 10_000L)
        val active = A2aConnection("still-active", signingScope, "Desktop", time, 10_000L)
        val expired = A2aConnection("will-expire", signingScope, "Portable", time, 2_000L)

        withStore(file, now = { time }) { store ->
            assertTrue(store.register(revoked))
            assertTrue(store.register(active))
            assertTrue(store.register(expired))
            store.revoke(revoked.id)
        }

        time = 2_000L
        withStore(file, now = { time }) { store ->
            assertFalse(store.isActive(revoked.id, signingScope))
            assertFalse(store.isActive(expired.id, signingScope))
            assertFalse(store.isActive(active.id, "another-key"))
            assertTrue(store.isActive(active.id, signingScope))
            assertEquals(listOf(active), store.connections.first())
        }
    }

    @Test
    fun `phone decisions persist and unfinished launches are not repeated after a restart`() = runBlocking {
        val file = File(temp.root, "phone-tasks.preferences_pb")
        val scope = "signing-scope"
        val owner = "connection-owner"
        var time = 1_000L
        val deadline = time + 300_000L
        var interruptedId = ""
        var deniedId = ""
        var expiredId = ""
        withStore(file, now = { time }) { store ->
            assertTrue(store.register(A2aConnection(owner, scope, "Laptop", time, deadline + 90_000L)))
            assertTrue(store.setPhoneTaskAccess(owner, scope, true))
            val inbox = store.phoneTasks
            interruptedId = inbox.submit(owner, scope, "interrupted", "example.app").id
            deniedId = inbox.submit(owner, scope, "denied", "example.app").id
            expiredId = inbox.submit(owner, scope, "expired", "example.app").id
            assertEquals(PhoneTaskState.LAUNCHING, inbox.settlePending(owner, scope, interruptedId, PhoneTaskState.LAUNCHING)?.state)
            assertEquals(PhoneTaskState.DENIED, inbox.settlePending(owner, scope, deniedId, PhoneTaskState.DENIED)?.state)
            assertTrue(store.register(A2aConnection("another-connection", scope, "Desktop", time, deadline + 90_000L)))
        }

        time = deadline
        withStore(file, now = { time }) { store ->
            val inbox = store.phoneTasks
            assertEquals(A2aTaskState.FAILED, inbox.get(owner, scope, interruptedId)?.state)
            assertTrue(inbox.get(owner, scope, interruptedId)?.error.orEmpty().contains("unknown"))
            assertEquals(A2aTaskState.REJECTED, inbox.get(owner, scope, deniedId)?.state)
            assertEquals(A2aTaskState.FAILED, inbox.get(owner, scope, expiredId)?.state)
            assertNull(inbox.launch(owner, scope, interruptedId) { error("interrupted task must not run again") })
            assertNull(inbox.launch(owner, scope, expiredId) { error("expired task must not run") })
            assertTrue(inbox.pending(scope).first().isEmpty())
        }
    }

    private suspend fun withStore(
        file: File,
        now: () -> Long,
        cipher: SecureKeyCipher = FixtureCipher,
        snapshots: File? = null,
        use: suspend (A2aConnectionStore) -> Unit,
    ) {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.IO + job)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            use(A2aConnectionStore(store, now, cipher, resultDirectory = snapshots))
        } finally {
            job.cancelAndJoin()
        }
    }

    private object FixtureCipher : SecureKeyCipher {
        override suspend fun encrypt(plain: String): String = Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))
        override suspend fun decrypt(stored: String): String = Base64.getDecoder().decode(stored).toString(Charsets.UTF_8)
    }
}
