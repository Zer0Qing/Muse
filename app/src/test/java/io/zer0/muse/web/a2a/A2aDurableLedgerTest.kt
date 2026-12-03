package io.zer0.muse.web.a2a

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.zer0.ai.ChatService
import io.zer0.ai.core.ChatCompletion
import io.zer0.ai.core.MessageRole
import io.zer0.ai.core.UIMessage
import io.zer0.common.AppJson
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.session.MessageFtsRuntime
import io.zer0.muse.data.session.MessageImageStore
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class A2aDurableLedgerTest {
    @Test
    fun `standard requests acknowledge queued tasks cancel and page within a single owner`() = withDatabase { db, sessions ->
        val modelStarted = CompletableDeferred<Unit>()
        val releaseModel = CompletableDeferred<Unit>()
        val service = mockk<ChatService>()
        val assistants = mockk<AssistantRepository>()
        coEvery { assistants.getById("default") } returns null
        coEvery { service.completeText(messages = any(), temperature = null, maxTokens = null, tools = null) } coAnswers {
            modelStarted.complete(Unit)
            releaseModel.await()
            ChatCompletion(text = "text result")
        }
        val handler = A2aHandler(service, sessions, assistants, "test", db)
        val endpoint = A2aRpcEndpoint(handler)

        withTimeout(10_000L) {
            val serverScope = this
            suspend fun rpc(method: String, params: JsonObject, owner: String = "connection-a"): JsonObject {
                val request = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", "envelope")
                    put("method", method)
                    put("params", params)
                }
                return requireNotNull(endpoint.handle(request.toString(), owner, "1.0", serverScope))
            }
            fun sendParams(messageId: String, immediately: Boolean, contextId: String? = null) = buildJsonObject {
                put("message", buildJsonObject {
                    put("messageId", messageId)
                    put("role", "ROLE_USER")
                    put("parts", JsonArray(listOf(buildJsonObject { put("text", "fixture") })))
                    contextId?.let { put("contextId", it) }
                })
                put("configuration", buildJsonObject { put("returnImmediately", immediately) })
            }
            fun result(response: JsonObject) = response.getValue("result").jsonObject
            fun task(response: JsonObject) = result(response).getValue("task").jsonObject
            fun state(task: JsonObject) = task.getValue("status").jsonObject.getValue("state").jsonPrimitive.content
            fun taskParams(id: String) = buildJsonObject { put("id", id) }
            fun error(response: JsonObject) = response.getValue("error").jsonObject.getValue("code").jsonPrimitive.int

            val first = task(rpc("SendMessage", sendParams("first-message", true)))
            val firstId = first.getValue("id").jsonPrimitive.content
            val contextId = first.getValue("contextId").jsonPrimitive.content
            assertEquals("TASK_STATE_SUBMITTED", state(first))
            assertNotEquals("first-message", firstId)
            modelStarted.await()
            assertEquals("TASK_STATE_WORKING", state(result(rpc("GetTask", taskParams(firstId)))))
            assertEquals(A2aErrors.TASK_NOT_FOUND, error(rpc("GetTask", taskParams(firstId), owner = "connection-b")))

            val duplicate = async { task(rpc("SendMessage", sendParams("first-message", false))) }
            val queued = task(rpc("SendMessage", sendParams("queued-message", true, contextId)))
            val queuedId = queued.getValue("id").jsonPrimitive.content
            assertEquals("TASK_STATE_SUBMITTED", state(queued))
            assertEquals("TASK_STATE_CANCELED", state(result(rpc("CancelTask", taskParams(queuedId)))))
            assertEquals(A2aErrors.TASK_NOT_CANCELABLE, error(rpc("CancelTask", taskParams(queuedId))))

            releaseModel.complete(Unit)
            val completed = duplicate.await()
            assertEquals(firstId, completed.getValue("id").jsonPrimitive.content)
            assertEquals("TASK_STATE_COMPLETED", state(completed))
            val artifact = completed.getValue("artifacts").jsonArray.single().jsonObject
            assertTrue(artifact.getValue("artifactId").jsonPrimitive.content.isNotEmpty())
            assertEquals("text result", artifact.getValue("parts").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)

            val firstPage = result(rpc("ListTasks", buildJsonObject {
                put("pageSize", 1)
                put("contextId", contextId)
            }))
            assertEquals(2, firstPage.getValue("totalSize").jsonPrimitive.int)
            val cursor = firstPage.getValue("nextPageToken").jsonPrimitive.content
            assertTrue(cursor.isNotEmpty())
            val cursorParams = buildJsonObject {
                put("pageSize", 1)
                put("contextId", contextId)
                put("pageToken", cursor)
            }
            val lastPage = result(rpc("ListTasks", cursorParams))
            assertEquals("", lastPage.getValue("nextPageToken").jsonPrimitive.content)
            assertNotEquals(firstPage.getValue("tasks").jsonArray.single(), lastPage.getValue("tasks").jsonArray.single())
            assertEquals(A2aErrors.INVALID_PARAMS, error(rpc("ListTasks", cursorParams, owner = "connection-b")))
            val foreignPage = result(rpc("ListTasks", JsonObject(emptyMap()), owner = "connection-b"))
            assertEquals(0, foreignPage.getValue("totalSize").jsonPrimitive.int)
        }
        coVerify(exactly = 1) { service.completeText(messages = any(), temperature = null, maxTokens = null, tools = null) }
    }

    @Test
    fun `revoking a connection cancels its queue and prevents its late reply from committing`() = withDatabase { db, sessions ->
        val firstOwner = "connection-a"
        val otherOwner = "connection-b"
        val allowed = mutableSetOf(firstOwner, otherOwner)
        val modelStarted = CompletableDeferred<Unit>()
        val releaseModel = CompletableDeferred<Unit>()
        val service = mockk<ChatService>()
        val assistants = mockk<AssistantRepository>()
        coEvery { assistants.getById("default") } returns null
        coEvery { service.completeText(messages = any(), temperature = null, maxTokens = null, tools = null) } coAnswers {
            if (modelStarted.complete(Unit)) withContext(NonCancellable) { releaseModel.await() }
            ChatCompletion(text = "late reply")
        }
        val handler = A2aHandler(service, sessions, assistants, "test", db, isConnectionActive = { it in allowed })

        withTimeout(10_000L) {
            val (first, queued, other) = coroutineScope {
                suspend fun enqueue(taskId: String, owner: String): A2aTask {
                    val message = A2aMessage(parts = listOf(A2aPart(text = "fixture")))
                    return handler.sendStandardMessage(MessageSendParams(message, taskId), owner, this@coroutineScope, true)
                }
                try {
                    val a = enqueue("running-before-revoke", firstOwner)
                    modelStarted.await()
                    val b = enqueue("queued-before-revoke", firstOwner)
                    val c = enqueue("other-connection", otherOwner)
                    handler.revokeConnection(firstOwner) { allowed.remove(firstOwner) }
                    Triple(a, b, c)
                } finally {
                    releaseModel.complete(Unit)
                }
            }
            assertEquals(A2aTaskState.CANCELED, handler.getTask(first.id, firstOwner)?.state)
            assertEquals(A2aTaskState.CANCELED, handler.getTask(queued.id, firstOwner)?.state)
            assertEquals(A2aTaskState.COMPLETED, handler.getTask(other.id, otherOwner)?.state)
            for (task in listOf(first, queued)) {
                val sessionId = requireNotNull(db.a2aLedgerDao().sessionId(firstOwner, requireNotNull(task.contextId)))
                assertEquals(0, db.messageDao().countBySession(sessionId))
            }
        }
        coVerify(exactly = 2) { service.completeText(messages = any(), temperature = null, maxTokens = null, tools = null) }
    }

    @Test
    fun `restart recovers a task and context without duplicate messages`() = withDatabase { db, sessions ->
        val service = mockk<ChatService>()
        val assistants = mockk<AssistantRepository>()
        coEvery { assistants.getById("default") } returns null
        coEvery { service.completeText(messages = any(), temperature = null, maxTokens = null, tools = null) } returns
            ChatCompletion(text = "isolated reply")
        val first = A2aHandler(service, sessions, assistants, "test", db)
        val request = MessageSendParams(A2aMessage(parts = listOf(A2aPart(text = "original"))), taskId = "first")

        val completed = first.sendMessage(request, owner = "connection-a")
        val contextId = requireNotNull(completed.contextId)
        val sessionId = requireNotNull(db.a2aLedgerDao().sessionId("connection-a", contextId))
        assertEquals(A2aTaskState.COMPLETED, completed.state)
        assertEquals(2, db.messageDao().countBySession(sessionId))

        val restarted = A2aHandler(service, sessions, assistants, "test", db)
        assertNull(restarted.getTask("first", owner = "connection-b"))
        assertNull(restarted.cancelTask("first", owner = "connection-b"))
        assertEquals(completed, restarted.getTask("first", owner = "connection-a"))
        assertEquals(completed, restarted.sendMessage(request, owner = "connection-a"))
        assertEquals(2, db.messageDao().countBySession(sessionId))
        val collision = restarted.sendMessage(
            request.copy(message = A2aMessage(parts = listOf(A2aPart(text = "different request")))),
            owner = "connection-a",
        )
        assertEquals(A2aTaskState.FAILED, collision.state)
        val foreignContext = MessageSendParams(
            A2aMessage(contextId = contextId, parts = listOf(A2aPart(text = "follow-up"))),
            taskId = "second",
        )
        assertEquals(A2aTaskState.FAILED, restarted.sendMessage(foreignContext, owner = "connection-b").state)
        val followUp = restarted.sendMessage(foreignContext, owner = "connection-a")
        assertEquals(A2aTaskState.COMPLETED, followUp.state)
        assertEquals(4, db.messageDao().countBySession(sessionId))
        assertTrue(db.sessionDao().observeAgentSessions().first().isEmpty())
        assertTrue(db.sessionDao().observeActive().first().isEmpty())
        assertTrue(db.messageDao().searchMessageContentLike("%original%").isEmpty())
        coVerify(exactly = 2) { service.completeText(messages = any(), temperature = null, maxTokens = null, tools = null) }
    }

    @Test
    fun `abandoned receipt blocks replay and commit rolls back if it does not finish`() = withDatabase { db, sessions ->
        val worker = A2aDurableLedger(db, workerId = "prior-worker")
        val generation = ProcessWriteGate.generation
        val working = A2aTask(id = "interrupted", contextId = "ctx", state = A2aTaskState.WORKING)
        val request = MessageSendParams(A2aMessage(parts = listOf(A2aPart(text = "original"))), taskId = working.id)
        val hash = a2aIdentityDigest(AppJson.encodeToString(A2aMessage.serializer(), request.message))
        assertNull(worker.claim("client", working, hash, generation))
        val sessionId = worker.createContext("client", "ctx", generation)
        val otherSession = worker.createContext("another-client", "ctx", generation)
        assertNotEquals(sessionId, otherSession)

        val failedCommit = runCatching {
            worker.complete("client", working.copy(state = A2aTaskState.COMPLETED), generation) {
                check(sessions.appendMessagePair(
                    sessionId,
                    UIMessage(role = MessageRole.USER, content = "original"),
                    UIMessage(role = MessageRole.ASSISTANT, content = "partial"),
                ))
                error("interrupted terminal commit")
            }
        }
        assertTrue(failedCommit.isFailure)
        assertEquals(0, db.messageDao().countBySession(sessionId))
        val service = mockk<ChatService>()
        val restarted = A2aHandler(service, sessions, mockk(), "test", db)
        val prior = restarted.sendMessage(request, owner = "client")
        assertEquals(A2aTaskState.FAILED, prior.state)
        assertTrue(prior.error.orEmpty().contains("restart"))
        assertEquals(prior, restarted.getTask(working.id, owner = "client"))
        coVerify(exactly = 0) { service.completeText(messages = any(), temperature = null, maxTokens = null, tools = null) }
    }

    private fun withDatabase(block: suspend (MuseDb, SessionRepository) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).build()
        val oldFts5 = MessageFtsRuntime.useFts5
        MessageFtsRuntime.useFts5 = true
        try {
            val sessions = SessionRepository(db.sessionDao(), db.messageDao(), db, context, MessageImageStore(context.cacheDir))
            block(db, sessions)
        } finally {
            MessageFtsRuntime.useFts5 = oldFts5
            db.close()
        }
    }
}
