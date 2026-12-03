package io.zer0.muse.web

import android.app.Application
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.zer0.common.AppJson
import io.zer0.muse.channel.ChannelManager
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.agentbot.AgentBotRepository
import io.zer0.muse.data.agentbot.BotRoutineEntity
import io.zer0.muse.data.agentbot.BotTaskStatusMachine
import io.zer0.muse.data.agentbot.RoutineWorkflowStatus
import io.zer0.muse.data.agentbot.RoutineWorkflowShareSource
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.intent.ShareIntentHandler
import io.zer0.muse.notification.MuseNotificationTarget
import io.zer0.muse.web.a2a.PHONE_TASK_EXTENSION
import io.zer0.muse.web.a2a.PhoneRoutineDecision
import io.zer0.muse.web.a2a.PhoneTaskAccess
import io.zer0.muse.web.a2a.WorkflowShareDecision
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ConnectionServiceRoutesTest {
    @Test
    fun notificationOpensConnectionSettings() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val intent = Intent(Intent.ACTION_VIEW, MuseNotificationTarget.ConnectionService.deepLink)
        assertEquals(ShareIntentHandler.ShareResult.OpenConnectionService, ShareIntentHandler(context).handle(intent))
    }

    @Test
    fun browserRoutesAreAbsentWhileChannelAndA2aRoutesRemain() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.webServerConfigFlow } returns flowOf(
            WebServerConfig(enabled = true, port = port, password = "test-password", pin = "123456", jwtSecret = "test-signing-secret"),
        )
        val channels = mockk<ChannelManager>(relaxed = true)
        every { channels.channels } returns MutableStateFlow(emptyList())
        val server = WebServer(
            settings, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            ApplicationProvider.getApplicationContext<Application>(), mockk(relaxed = true), mockk(relaxed = true), channels,
        )
        try {
            assertTrue(server.start())
            assertEquals(404, request(port, "/").first)
            assertEquals(404, request(port, "/api/sessions").first)
            assertEquals(404, request(port, "/api/settings").first)
            assertEquals(404, request(port, "/assets/app.js").first)
            assertEquals(404, request(port, "/sw.js").first)
            assertEquals(404, request(port, "/ws").first)
            val discovery = request(port, "/.well-known/agent-card.json")
            assertEquals(200, discovery.first)
            val card = AppJson.parseToJsonElement(discovery.second).jsonObject
            val transport = card.getValue("supportedInterfaces").jsonArray.single().jsonObject
            assertEquals("JSONRPC", transport.getValue("protocolBinding").jsonPrimitive.content)
            assertEquals("1.0", transport.getValue("protocolVersion").jsonPrimitive.content)
            assertEquals("text/plain", card.getValue("defaultInputModes").jsonArray.single().jsonPrimitive.content)
            assertEquals(401, request(port, "/a2a", "POST", "{}").first)
            val login = request(port, "/api/auth/pin-login", "POST", """{"pin":"123456"}""")
            assertEquals(200, login.first)
            val token = AppJson.parseToJsonElement(login.second).jsonObject.getValue("token").jsonPrimitive.content
            assertEquals(200, request(port, "/a2a", "POST", "{}", token).first)
            val unknownVersion = request(
                port,
                "/a2a",
                "POST",
                """{"jsonrpc":"2.0","id":2,"method":"GetTask","params":{"id":"example"}}""",
                token,
                a2aVersion = "9.0",
            )
            assertEquals(200, unknownVersion.first)
            assertEquals(-32009, AppJson.parseToJsonElement(unknownVersion.second).jsonObject
                .getValue("error").jsonObject.getValue("code").jsonPrimitive.int)
            val unsupportedPart = request(
                port,
                "/a2a?A2A-Version=1.0",
                "POST",
                """{"jsonrpc":"2.0","id":3,"method":"SendMessage","params":{"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"url":"https://example.invalid/image.png"}]}}}""",
                token,
            )
            assertEquals(-32005, AppJson.parseToJsonElement(unsupportedPart.second).jsonObject
                .getValue("error").jsonObject.getValue("code").jsonPrimitive.int)
            val noId = request(port, "/a2a", "POST", """{"jsonrpc":"2.0","method":"ListTasks"}""", token, a2aVersion = "1.0")
            assertEquals(204, noId.first)
            assertTrue(request(port, "/webhook/feishu", "POST", "{}").first != 404)
        } finally {
            server.stop()
        }
    }

    @Test
    fun revokingOneConnectionPersistsAcrossServerRestartAndLeavesTheOtherActive() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.webServerConfigFlow } returns flowOf(
            WebServerConfig(enabled = true, port = port, password = "test-password", pin = "123456", jwtSecret = "revocation-fixture"),
        )
        val channels = mockk<ChannelManager>(relaxed = true)
        val context = ApplicationProvider.getApplicationContext<Application>()
        fun newServer() = WebServer(
            settings, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            context, mockk(relaxed = true), mockk(relaxed = true), channels,
        )
        fun login(path: String, body: String): WebServer.LoginResponse {
            val response = request(port, path, "POST", body)
            assertEquals(200, response.first)
            return AppJson.decodeFromString(WebServer.LoginResponse.serializer(), response.second)
        }

        val server = newServer()
        val (first, second) = try {
            assertTrue(server.start())
            val a = login("/api/auth/pin-login", """{"pin":"123456","clientName":"Laptop"}""")
            val b = login("/api/auth/login", """{"password":"test-password","clientName":"Desktop"}""")
            assertEquals(200, request(port, "/a2a", "POST", "{}", a.token).first)
            val connections = server.a2aConnections.first()
            assertEquals(setOf(a.connectionId, b.connectionId), connections.map { it.shortId }.toSet())
            val laptop = connections.single { it.shortId == a.connectionId }
            assertEquals("Laptop", laptop.name)
            server.revokeA2aConnection(laptop.id)
            assertEquals(401, request(port, "/a2a", "POST", "{}", a.token).first)
            assertEquals(200, request(port, "/a2a", "POST", "{}", b.token).first)
            a to b
        } finally {
            server.stop()
        }

        val restarted = newServer()
        try {
            assertTrue(restarted.start())
            assertEquals(401, request(port, "/a2a", "POST", "{}", first.token).first)
            assertEquals(200, request(port, "/a2a", "POST", "{}", second.token).first)
            assertEquals(listOf(second.connectionId), restarted.a2aConnections.first().map { it.shortId })
            assertEquals(200, request(port, "/api/auth/logout", "POST", "", second.token).first)
            assertEquals(401, request(port, "/a2a", "POST", "{}", second.token).first)
            assertTrue(restarted.a2aConnections.first().isEmpty())
        } finally {
            restarted.stop()
        }
    }

    @Test
    fun phoneTasksRequireConnectionAccessAndADeviceDecision() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.webServerConfigFlow } returns flowOf(
            WebServerConfig(enabled = true, port = port, password = "fixture", pin = "123456", jwtSecret = "phone-task-fixture"),
        )
        val context = ApplicationProvider.getApplicationContext<Application>()
        val server = WebServer(
            settings, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            context, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        )
        fun login(): WebServer.LoginResponse {
            val result = request(port, "/api/auth/pin-login", "POST", """{"pin":"123456"}""")
            assertEquals(200, result.first)
            return AppJson.decodeFromString(WebServer.LoginResponse.serializer(), result.second)
        }

        try {
            assertTrue(server.start())
            val first = login()
            val stranger = login()
            val connection = server.a2aConnections.first().single { it.shortId == first.connectionId }
            fun send(messageId: String, packageName: String = "example.reader", extension: Boolean = true) = phoneRpc(
                port, first.token, "SendMessage", phoneMessage(messageId, packageName), extension,
            )
            fun query(method: String, id: String, token: String = first.token) = phoneRpc(port, token, method, """{"id":"$id"}""")

            assertEquals(-32004, send("open-1").errorCode())
            assertTrue(server.setA2aPhoneTaskAccess(connection.id, true))
            assertEquals(-32008, send("open-1", extension = false).errorCode())
            val waiting = send("open-1").getValue("result").jsonObject.getValue("task").jsonObject
            val taskId = waiting.getValue("id").jsonPrimitive.content
            assertEquals("TASK_STATE_AUTH_REQUIRED", waiting.taskState())
            assertEquals(waiting, send("open-1").getValue("result").jsonObject.getValue("task").jsonObject)
            assertEquals(-32602, send("open-1", "example.changed").errorCode())
            assertEquals(-32001, query("GetTask", taskId, stranger.token).errorCode())
            assertEquals(-32001, query("CancelTask", taskId, stranger.token).errorCode())

            val pending = server.a2aPendingPhoneTasks.first().single()
            assertEquals(taskId, pending.id)
            var launches = 0
            assertEquals(true, server.approveA2aPhoneTask(pending) {
                assertEquals("example.reader", it)
                launches++
                true
            })
            assertNull(server.approveA2aPhoneTask(pending) { launches++; true })
            assertEquals(1, launches)
            val done = query("GetTask", taskId).getValue("result").jsonObject
            assertEquals("TASK_STATE_COMPLETED", done.taskState())
            assertEquals("Launch requested from Android.", done.getValue("artifacts").jsonArray.single().jsonObject
                .getValue("parts").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)

            val next = send("open-2").getValue("result").jsonObject.getValue("task").jsonObject.getValue("id").jsonPrimitive.content
            val nextPending = server.a2aPendingPhoneTasks.first().single()
            assertTrue(server.setA2aPhoneTaskAccess(connection.id, false))
            assertTrue(server.setA2aPhoneTaskAccess(connection.id, true))
            assertNull(server.approveA2aPhoneTask(nextPending) { error("withdrawn task must not launch") })
            assertEquals("TASK_STATE_CANCELED", query("GetTask", next).getValue("result").jsonObject.taskState())
            val listed = phoneRpc(port, first.token, "ListTasks", """{"pageSize":1}""").getValue("result").jsonObject
            assertEquals(2, listed.getValue("totalSize").jsonPrimitive.int)
            assertTrue(listed.getValue("nextPageToken").jsonPrimitive.content.isNotEmpty())
            assertTrue(server.a2aPendingPhoneTasks.first().isEmpty())
        } finally {
            server.stop()
        }
    }

    private fun phoneMessage(id: String, packageName: String) = """
        {"message":{"messageId":"$id","role":"ROLE_USER","parts":[{"text":"Open the app"}],
        "metadata":{"$PHONE_TASK_EXTENSION":{"action":"open_app","packageName":"$packageName"}}}}
    """.trimIndent()

    @Test
    fun approvedWorkflowUsesOneLocalRunAndSupportsScopedStatusAndCancellation() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.webServerConfigFlow } returns flowOf(
            WebServerConfig(enabled = true, port = port, password = "fixture", pin = "123456", jwtSecret = "workflow-run-fixture"),
        )
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java).allowMainThreadQueries().build()
        var allowed = true
        val repo = AgentBotRepository(
            db.botTaskDao(), db.taskRunDao(), db.taskStepDao(), db.botEventDao(), db.approvalRequestDao(),
            db.publicationOutboxDao(), db.botBindingDao(), database = db, isRemoteRoutineAllowed = { allowed },
        )
        val routine = BotRoutineEntity(
            routineId = "test-workflow", botId = "assistant-a", title = "Check the labels", goalPrompt = "Compare two labels",
            stepsSummary = "Read label A\nCompare label B", runStepByStep = true,
        )
        db.botRoutineDao().upsert(routine)
        val server = WebServer(
            settings, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            context, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            agentTasks = repo, taskScheduler = mockk(relaxed = true), workflowsEnabled = { true },
        )
        fun login(): WebServer.LoginResponse {
            val response = request(port, "/api/auth/pin-login", "POST", """{"pin":"123456"}""")
            assertEquals(200, response.first)
            return AppJson.decodeFromString(WebServer.LoginResponse.serializer(), response.second)
        }
        fun params(messageId: String) = """
            {"message":{"messageId":"$messageId","role":"ROLE_USER","parts":[{"text":"Run the saved automation"}],
              "metadata":{"$PHONE_TASK_EXTENSION":{"action":"run_workflow","routineId":"${routine.routineId}"}}}}
        """.trimIndent()
        try {
            assertTrue(server.start())
            val laptop = login()
            val other = login()
            val connection = server.a2aConnections.first().single { it.shortId == laptop.connectionId }
            fun send(messageId: String) = phoneRpc(port, laptop.token, "SendMessage", params(messageId), extension = true)
            assertEquals(-32004, send("run-first").errorCode())
            assertTrue(server.setA2aPhoneTaskAccess(connection.id, enabled = true, access = PhoneTaskAccess.WORKFLOW_RUN))
            val receipt = send("run-first").getValue("result").jsonObject.getValue("task").jsonObject
            val taskId = receipt.getValue("id").jsonPrimitive.content
            val pending = server.a2aPendingPhoneTasks.first().single()
            val preview = requireNotNull(server.previewA2aWorkflowRun(pending))
            assertTrue(db.routineWorkflowRunDao().getAll().isEmpty())
            assertTrue(repo.updateRoutinePlan(routine, "New title", routine.goalPrompt, "Read new label A\nCompare label B"))
            assertEquals(PhoneRoutineDecision.CHANGED, server.approveA2aWorkflowRun(pending, preview) { true })
            val fresh = requireNotNull(server.previewA2aWorkflowRun(pending))
            assertEquals(PhoneRoutineDecision.STARTED, server.approveA2aWorkflowRun(pending, fresh) { true })
            assertEquals(PhoneRoutineDecision.UNAVAILABLE, server.approveA2aWorkflowRun(pending, fresh) { true })
            val root = db.routineWorkflowRunDao().getAll().single()
            assertTrue(requireNotNull(db.sessionDao().getById(root.originSessionId)).ignoreMemory)
            assertEquals(connection.id, root.remoteOwner)
            assertEquals("TASK_STATE_SUBMITTED", send("run-first").getValue("result").jsonObject.getValue("task").jsonObject.taskState())
            val query = """{"id":"$taskId"}"""
            assertEquals(-32001, phoneRpc(port, other.token, "GetTask", query, extension = true).errorCode())
            assertEquals(-32001, phoneRpc(port, other.token, "CancelTask", query, extension = true).errorCode())
            val running = phoneRpc(port, laptop.token, "GetTask", query, extension = true).getValue("result").jsonObject
            assertEquals(root.runId, running.getValue("metadata").jsonObject.getValue(PHONE_TASK_EXTENSION).jsonObject
                .getValue("runId").jsonPrimitive.content)
            phoneRpc(port, laptop.token, "CancelTask", query, extension = true).getValue("result")
            assertEquals(RoutineWorkflowStatus.STOPPING, db.routineWorkflowRunDao().get(root.runId)?.status)
            assertNull(repo.claimAndOpenRun(root.firstTaskId))
            assertEquals(listOf(root.firstTaskId), repo.listStoppingRoutineWorkflows())
            repo.transition(root.firstTaskId, BotTaskStatusMachine.Event.CANCEL_REQUEST)
            repo.transition(root.firstTaskId, BotTaskStatusMachine.Event.CANCEL_CONFIRM)
            assertTrue(repo.listStoppingRoutineWorkflows().isEmpty())
            assertEquals("TASK_STATE_CANCELED",
                phoneRpc(port, laptop.token, "GetTask", query, extension = true).getValue("result").jsonObject.taskState())

            send("run-second").getValue("result")
            val second = server.a2aPendingPhoneTasks.first().single()
            assertEquals(PhoneRoutineDecision.STARTED,
                server.approveA2aWorkflowRun(second, requireNotNull(server.previewA2aWorkflowRun(second))) { true })
            val secondRun = db.routineWorkflowRunDao().getAll().single { it.runId != root.runId }
            val step = requireNotNull(repo.getTask(secondRun.firstTaskId))
            assertTrue(repo.mayExecuteRoutineWorkflowTask(step))
            assertTrue(server.setA2aPhoneTaskAccess(connection.id, enabled = false, access = PhoneTaskAccess.WORKFLOW_RUN))
            allowed = false
            assertTrue(!repo.mayExecuteRoutineWorkflowTask(step))
            repo.reconcileRemoteRoutineAccess()
            assertEquals(RoutineWorkflowStatus.STOPPING, db.routineWorkflowRunDao().get(secondRun.runId)?.status)
        } finally {
            server.stop()
            db.close()
        }
    }

    @Test
    fun changedOutputRequiresReviewOfANewDevicePreview() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.webServerConfigFlow } returns flowOf(
            WebServerConfig(enabled = true, port = port, password = "fixture", pin = "123456", jwtSecret = "share-result-fixture"),
        )
        val context = ApplicationProvider.getApplicationContext<Application>()
        val runId = "2b9be4f4-77e0-4949-939b-47f3c9918001"
        val repo = mockk<AgentBotRepository>()
        val workspace = mockk<WorkspaceManager>()
        val source = RoutineWorkflowShareSource.File("origin-session", "reports/notes.txt", "notes.txt", "accepted-review")
        coEvery { repo.readRoutineWorkflowShareSource(runId, "notes.txt") } returns source
        val scope = setOf("work")
        coEvery { workspace.sessionMountIds(source.sessionId) } returns scope
        var contents = "First preview"
        coEvery { workspace.readTextSnapshot(source.targetRef, maxChars = any(), scope = scope) } coAnswers { contents }
        val server = WebServer(
            settings, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            context, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            agentTasks = repo, workspaceManager = workspace,
        )
        try {
            assertTrue(server.start())
            val login = request(port, "/api/auth/pin-login", "POST", """{"pin":"123456"}""")
            val connected = AppJson.decodeFromString(WebServer.LoginResponse.serializer(), login.second)
            val connection = server.a2aConnections.first().single { it.shortId == connected.connectionId }
            assertTrue(server.setA2aPhoneTaskAccess(connection.id, enabled = true, access = PhoneTaskAccess.WORKFLOW_RESULT))
            val params = """
                {"message":{"messageId":"share-output","role":"ROLE_USER","parts":[{"text":"Share notes"}],
                  "metadata":{"$PHONE_TASK_EXTENSION":{"action":"share_workflow_result","runId":"$runId","fileName":"notes.txt"}}}}
            """.trimIndent()
            val reply = phoneRpc(port, connected.token, "SendMessage", params, extension = true)
            val taskId = reply.getValue("result").jsonObject.getValue("task").jsonObject.getValue("id").jsonPrimitive.content
            val pending = server.a2aPendingPhoneTasks.first().single()
            val preview = requireNotNull(server.previewA2aWorkflowResult(pending))
            assertEquals("First preview", preview.result.text)

            contents = "Changed preview"
            assertEquals(WorkflowShareDecision.CHANGED, server.approveA2aWorkflowResult(pending, preview) { true })
            val current = phoneRpc(port, connected.token, "GetTask", """{"id":"$taskId"}""", extension = true)
                .getValue("result").jsonObject
            assertEquals("TASK_STATE_AUTH_REQUIRED", current.taskState())
            assertTrue("artifacts" !in current)
            val updated = requireNotNull(server.previewA2aWorkflowResult(pending))
            assertEquals("Changed preview", updated.result.text)
            assertEquals(WorkflowShareDecision.UNAVAILABLE, server.approveA2aWorkflowResult(pending, updated) { false })
        } finally {
            server.stop()
        }
    }

    private fun phoneRpc(port: Int, token: String, method: String, params: String, extension: Boolean = false): JsonObject {
        val response = request(
            port, "/a2a", "POST", """{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""",
            token, a2aVersion = "1.0", extensions = PHONE_TASK_EXTENSION.takeIf { extension },
        )
        assertEquals(200, response.first)
        return AppJson.parseToJsonElement(response.second).jsonObject
    }

    private fun JsonObject.errorCode() = getValue("error").jsonObject.getValue("code").jsonPrimitive.int

    private fun JsonObject.taskState() = getValue("status").jsonObject.getValue("state").jsonPrimitive.content

    private fun request(
        port: Int,
        path: String,
        method: String = "GET",
        body: String? = null,
        token: String? = null,
        a2aVersion: String? = null,
        extensions: String? = null,
    ): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as? HttpURLConnection
            ?: error("expected an HTTP connection")
        return try {
            connection.requestMethod = method
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            a2aVersion?.let { connection.setRequestProperty("A2A-Version", it) }
            extensions?.let { connection.setRequestProperty("A2A-Extensions", it) }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            code to (if (code < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            connection.disconnect()
        }
    }
}
