package io.zer0.muse.data.agentbot

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.zer0.ai.core.ChatStreamEvent
import io.zer0.ai.core.MessageRole
import io.zer0.ai.core.UIMessage
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.data.session.SessionRepository
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AgentStreamCoordinatorTest {

    private lateinit var db: MuseDb
    private lateinit var repo: AgentBotRepository
    private lateinit var sessions: SessionRepository
    private lateinit var publication: PublicationService

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java)
            // messages_fts 是裸 SQL 建的虚拟表，不在 Room 实体里；不建它的话
            // appendMessage 在事务内同步 FTS 时抛 SQLITE_ERROR，整笔写入被回滚 ——
            // 消息"写成功"却查不到，看起来像会话持久化坏了。
            .addCallback(
                object : androidx.room.RoomDatabase.Callback() {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL(io.zer0.muse.data.session.MessageFtsDdl.createSql(useFts5 = false))
                    }
                },
            )
            .allowMainThreadQueries()
            .build()
        repo = AgentBotRepository(
            taskDao = db.botTaskDao(),
            runDao = db.taskRunDao(),
            stepDao = db.taskStepDao(),
            eventDao = db.botEventDao(),
            approvalDao = db.approvalRequestDao(),
            publicationDao = db.publicationOutboxDao(),
            bindingDao = db.botBindingDao(),
            database = db,
        )
        sessions = SessionRepository(
            sessionDao = db.sessionDao(),
            messageDao = db.messageDao(),
            database = db,
            context = context,
            messageImageStore = io.zer0.muse.data.session.MessageImageStore(
                java.io.File(context.cacheDir, "muse_images_stream_test"),
            ),
        )
        publication = PublicationService(db = db, repository = repo, sessionRepository = sessions)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `plain streaming text publishes without requiring bot_say tool`() = runBlocking {
        val sessionId = sessions.createAgentSession("bot-1")
        val drafts = mutableListOf<String>()
        val coordinator = AgentStreamCoordinator(
            streamingClient = { _, _, _, _, _ ->
                flowOf(
                    ChatStreamEvent.ReasoningDelta("先想一下"),
                    ChatStreamEvent.ContentDelta("你好，"),
                    ChatStreamEvent.ContentDelta("马上帮你处理"),
                    ChatStreamEvent.Done("stop"),
                )
            },
            publication = publication,
            governor = BotResourceGovernor(),
        )
        val identity = AgentTurnIdentity(
            assistantId = "bot-1",
            sessionId = sessionId,
            requestId = "msg-u1",
            requestRevision = 1L,
        )
        val outcome = coordinator.runStreamingTurn(
            identity = identity,
            systemPrompt = "test",
            history = emptyList(),
            userText = "你好",
            currentRequestRevision = { 1L },
            onDraft = { drafts += it.text },
        )

        assertFalse(outcome.requestSuperseded)
        assertEquals("你好，马上帮你处理", outcome.text)
        assertEquals("先想一下", outcome.reasoning)
        assertTrue(outcome.publishedMessageId.isNotBlank())
        assertTrue(drafts.contains("你好，"))
        assertTrue(drafts.last() == "你好，马上帮你处理")
    }

    @Test
    fun turnAttachmentsOnlyChangeTheCurrentModelMessage() = runBlocking {
        val sessionId = sessions.createAgentSession("bot-1")
        val preference = "Use three short bullets"
        val skill = "Find the decisions and open questions"
        val firstText = "Explain this"
        val firstId = sessions.appendMessage(sessionId, UIMessage(role = MessageRole.USER, content = firstText))
        val firstIdentity = AgentTurnIdentity("bot-1", sessionId, firstId, 1L)
        val received = mutableListOf<List<UIMessage>>()
        val coordinator = AgentStreamCoordinator(
            streamingClient = { messages, _, _, _, _ ->
                received += messages
                flowOf(ChatStreamEvent.ContentDelta("First answer"), ChatStreamEvent.Done("stop"))
            },
            publication = publication,
            governor = BotResourceGovernor(),
        )

        val first = coordinator.runStreamingTurn(
            identity = firstIdentity,
            systemPrompt = "test",
            history = emptyList(),
            userText = firstText,
            currentRequestRevision = { 1L },
            replyPreference = preference,
            selectedSkillInstructions = skill,
        )
        assertTrue(first.publishedMessageId.isNotBlank())
        val persisted = sessions.getRecentMessages(sessionId, 10)
        assertEquals(firstText, persisted.single { it.role == MessageRole.USER }.content)
        assertTrue(persisted.none { preference in it.content || skill in it.content })

        coordinator.runStreamingTurn(
            identity = firstIdentity.copy(requestId = "next-request", requestRevision = 2L),
            systemPrompt = "test",
            history = persisted,
            userText = "Next question",
            currentRequestRevision = { 2L },
        )
        assertEquals(MessageRole.USER, received[0].last().role)
        assertTrue(preference in received[0].last().content)
        assertTrue(skill in received[0].last().content)
        assertTrue(received[1].none { preference in it.content || skill in it.content })
    }

    @Test
    fun `launch_mission auto-adds default ok reaction and parses choices`() = runBlocking {
        val sessionId = sessions.createAgentSession("bot-1")
        val coordinator = AgentStreamCoordinator(
            streamingClient = { _, _, _, _, _ ->
                flowOf(
                    ChatStreamEvent.ContentDelta("好，我来在这台电脑上帮你跑一下"),
                    ChatStreamEvent.ToolCallDelta(
                        index = 0,
                        id = "call-1",
                        name = AgentStreamCoordinator.TOOL_LAUNCH_MISSION,
                        argumentsDelta = """{"goal":"安装环境并检测","acceptance":"汇报结果","resource_scope":"work/"}""",
                    ),
                    ChatStreamEvent.ToolCallDelta(
                        index = 1,
                        id = "call-2",
                        name = AgentStreamCoordinator.TOOL_OFFER_CHOICES,
                        argumentsDelta = """{"prompt":"你想怎么继续？","options":[{"label":"换替代方案"},{"label":"先导出报告"}]}""",
                    ),
                    ChatStreamEvent.Done("tool_calls"),
                )
            },
            publication = publication,
            governor = BotResourceGovernor(),
        )
        val identity = AgentTurnIdentity(
            assistantId = "bot-1",
            sessionId = sessionId,
            requestId = "msg-u2",
            requestRevision = 1L,
        )

        val outcome = coordinator.runStreamingTurn(
            identity = identity,
            systemPrompt = "",
            history = emptyList(),
            userText = "帮我装一下",
            currentRequestRevision = { 1L },
        )

        assertEquals(1, outcome.dispatches.size)
        assertEquals("安装环境并检测", outcome.dispatches.first().goal)
        assertEquals(1, outcome.reactions.size)
        assertEquals("👌", outcome.reactions.first().emoji)
        assertEquals("msg-u2", outcome.reactions.first().targetMessageId)
        assertNotNull(outcome.choiceOffer)
        assertEquals(2, outcome.choiceOffer?.options?.size)
    }

    @Test
    fun `status tool returns the requested older attempt to the model without any host tools`() = runBlocking {
        val sessionId = sessions.createAgentSession("bot-1")
        val task = repo.createTask("bot-1", sessionId, "source", "Review documents", "")
        val first = requireNotNull(repo.openRun(task.taskId))
        repo.closeRun(first.runId, TaskRunStatus.UNKNOWN)
        val second = requireNotNull(repo.claimAndOpenRun(task.taskId)).second
        var rounds = 0
        val coordinator = AgentStreamCoordinator(
            streamingClient = { messages, tools, _, _, _ ->
                assertTrue(tools.any { it.name == AgentStreamCoordinator.TOOL_MISSION_STATUS })
                if (rounds++ == 0) {
                    flowOf(
                        ChatStreamEvent.ToolCallDelta(
                            index = 0, id = "status",
                            name = AgentStreamCoordinator.TOOL_MISSION_STATUS,
                            argumentsDelta = """{"task_id":"${task.taskId}","attempt":1}""",
                        ),
                        ChatStreamEvent.Done("tool_calls"),
                    )
                } else {
                    val result = messages.last { it.role == MessageRole.TOOL }.content
                    assertTrue(first.runId in result)
                    assertFalse(second.runId in result)
                    assertFalse("current_task_status" in result)
                    assertTrue(TaskRunStatus.UNKNOWN in result)
                    flowOf(ChatStreamEvent.ContentDelta("The first attempt needs verification."), ChatStreamEvent.Done("stop"))
                }
            },
            publication = publication,
            governor = BotResourceGovernor(),
            dependencies = AgentStreamCoordinatorDependencies(agentBotRepository = repo),
        )

        val outcome = coordinator.runStreamingTurn(
            identity = AgentTurnIdentity("bot-1", sessionId, "status-request", 1L),
            systemPrompt = "test", history = emptyList(), userText = "What happened in the first attempt?",
            currentRequestRevision = { 1L },
        )

        assertEquals("The first attempt needs verification.", outcome.text)
        assertEquals(2, rounds)
        assertTrue(outcome.dispatches.isEmpty())
        assertEquals(listOf(second.runId, first.runId), repo.listRuns(task.taskId).map { it.runId })
    }

    @Test
    fun `conversation mission lookup requires ownership and exact run and can include delegated work`() = runBlocking {
        val sessionId = sessions.createAgentSession("bot-1")
        val otherSession = sessions.createAgentSession("bot-1")
        val task = repo.createTask("bot-2", sessionId, "source", "Delegate review", "")
        val foreign = repo.createTask("bot-1", otherSession, "other-source", "Other conversation", "")
        val foreignRun = requireNotNull(repo.openRun(foreign.taskId))
        val (claimed, run) = requireNotNull(repo.claimAndOpenRun(task.taskId))
        val identity = AgentTurnIdentity("bot-1", sessionId, "status-request", 1L)
        val generation = ProcessWriteGate.generation

        assertEquals(run.runId, repo.readConversationMission(identity, generation, task.taskId)?.run?.runId)
        assertEquals(run.runId, repo.recentConversationMissions(identity, generation).single().runId)
        assertNull(repo.readConversationMission(identity, generation, task.taskId, runId = foreignRun.runId))
        assertNull(repo.readConversationMission(identity, generation, task.taskId, attempt = 77))
        assertNull(repo.readConversationMission(identity, generation, foreign.taskId))
        assertNull(repo.readConversationMission(identity.copy(assistantId = "stranger"), generation, task.taskId))
        assertNull(repo.readConversationMission(identity, generation - 1, task.taskId))
        val target = requireNotNull(repo.conversationMissionSteeringTarget(identity, generation, task.taskId, run.runId))
        assertEquals(TaskSteeringTarget.from(claimed), target)

        repo.closeRun(run.runId, TaskRunStatus.UNKNOWN)
        val newer = requireNotNull(repo.openRun(task.taskId))
        assertFalse(repo.recordTaskSteering(target, "Do not redirect", generation, run.runId) { true })
        assertTrue(repo.recordTaskSteering(target, "Keep focus", generation, newer.runId) { it == newer.runId })
    }

    @Test
    fun `chat steering returns refusal instead of acknowledging a stale run`() = runBlocking {
        val sessionId = sessions.createAgentSession("bot-1")
        var calls = 0
        var rounds = 0
        val coordinator = AgentStreamCoordinator(
            streamingClient = { messages, _, _, _, _ ->
                if (rounds++ == 0) {
                    flowOf(
                        ChatStreamEvent.ToolCallDelta(
                            index = 0, id = "steer", name = AgentStreamCoordinator.TOOL_STEER_MISSION,
                            argumentsDelta = """{"task_id":"task-1","run_id":"run-1","instruction":"Only review it"}""",
                        ),
                        ChatStreamEvent.Done("tool_calls"),
                    )
                } else {
                    assertTrue(messages.last { it.role == MessageRole.TOOL }.content.startsWith("Error:"))
                    flowOf(ChatStreamEvent.ContentDelta("That run has ended."), ChatStreamEvent.Done("stop"))
                }
            },
            publication = publication,
            governor = BotResourceGovernor(),
        )

        val outcome = coordinator.runStreamingTurn(
            identity = AgentTurnIdentity("bot-1", sessionId, "steering-request", 1L),
            systemPrompt = "test", history = emptyList(), userText = "Only review it.",
            currentRequestRevision = { 1L },
            onSteerMission = { taskId, runId, instruction ->
                assertEquals(Triple("task-1", "run-1", "Only review it"), Triple(taskId, runId, instruction))
                calls++
                false
            },
        )

        assertEquals(1, calls)
        assertEquals("That run has ended.", outcome.text)
        assertTrue(outcome.dispatches.isEmpty())
    }

    @Test
    fun `superseded streaming turn drops publish and side actions`() = runBlocking {
        val sessionId = sessions.createAgentSession("bot-1")
        val coordinator = AgentStreamCoordinator(
            streamingClient = { _, _, _, _, _ ->
                flowOf(
                    ChatStreamEvent.ContentDelta("过时的回复"),
                    ChatStreamEvent.Done("stop"),
                )
            },
            publication = publication,
            governor = BotResourceGovernor(),
        )
        val identity = AgentTurnIdentity(
            assistantId = "bot-1",
            sessionId = sessionId,
            requestId = "msg-old",
            requestRevision = 1L,
        )
        val outcome = coordinator.runStreamingTurn(
            identity = identity,
            systemPrompt = "",
            history = emptyList(),
            userText = "旧问题",
            currentRequestRevision = { 2L },
        )

        assertTrue(outcome.requestSuperseded)
        assertEquals("", outcome.publishedMessageId)
    }

    @Test
    fun `foreground MCP approval allows only the displayed call arguments`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sessionId = sessions.createAgentSession("bot-approval")
        val calls = mutableListOf<Map<String, String>>()
        val registry = io.zer0.muse.tools.ToolRegistry(context)
        registry.register(
            io.zer0.muse.tools.ToolRegistry.ToolDef(
                name = "mcp_server-1__lookup",
                description = "[MCP server=server-1 tool=lookup] Search records",
                parameters = mapOf("query" to "Search query"),
                category = "mcp",
                riskLevel = io.zer0.muse.tools.ToolRiskLevel.NORMAL,
            ),
        ) { args ->
            calls += args
            "found"
        }
        val configStore = io.zer0.muse.tools.ToolConfigStore(context).also {
            it.setPolicy("mcp_server-1__lookup", io.zer0.muse.tools.ToolApprovalPolicy.ASK_EVERY_TIME)
        }
        var streamCount = 0
        val coordinator = AgentStreamCoordinator(
            streamingClient = { messages, _, _, _, _ ->
                if (streamCount++ == 0) {
                    flowOf(
                        ChatStreamEvent.ToolCallDelta(
                            index = 0,
                            id = "call-exact",
                            name = "mcp_server-1__lookup",
                            argumentsDelta = """{"query":"exact value"}""",
                        ),
                        ChatStreamEvent.Done("tool_calls"),
                    )
                } else {
                    assertTrue(messages.any { it.role == io.zer0.ai.core.MessageRole.TOOL && it.content.contains("found") })
                    flowOf(ChatStreamEvent.ContentDelta("已完成"), ChatStreamEvent.Done("stop"))
                }
            },
            publication = publication,
            governor = BotResourceGovernor(),
            dependencies = AgentStreamCoordinatorDependencies(
                toolRegistry = registry,
                toolConfigStore = configStore,
            ),
        )
        val approvalRequests = mutableListOf<AgentStreamCoordinator.ForegroundMcpApproval>()

        coordinator.runStreamingTurn(
            identity = AgentTurnIdentity("bot-approval", sessionId, "approval-request", 1L),
            systemPrompt = "",
            history = emptyList(),
            userText = "Search for this",
            assistant = io.zer0.muse.data.assistant.AssistantEntity(
                id = "bot-approval",
                name = "Approval",
                mcpServerIdsJson = """["server-1"]""",
            ),
            currentRequestRevision = { 1L },
            onMcpApproval = { request ->
                approvalRequests += request
                true
            },
        )

        assertEquals(1, approvalRequests.size)
        assertEquals("server-1", approvalRequests.single().serverId)
        assertEquals("lookup", approvalRequests.single().toolName)
        assertEquals("""{"query":"exact value"}""", approvalRequests.single().argumentsJson)
        assertEquals(listOf(mapOf("query" to "exact value")), calls)
    }

    @Test
    fun `foreground clipboard approval keeps parameters private and honors denial or withdrawal`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sessionId = sessions.createAgentSession("bot-clipboard")
        val writes = mutableListOf<String>()
        val registry = io.zer0.muse.tools.ToolRegistry(context)
        registry.registerOutcomeWithContext(
            io.zer0.muse.tools.ToolRegistry.ToolDef(
                name = "clipboard_write",
                description = "Write clipboard text",
                parameters = mapOf("text" to "Text"),
                category = "built-in",
                riskLevel = io.zer0.muse.tools.ToolRiskLevel.NORMAL,
            ),
        ) { args, execution ->
            assertTrue(execution?.allowsForegroundClipboard == true)
            assertEquals(sessionId, execution?.sessionId)
            writes += args.getValue("text")
            io.zer0.muse.tools.ToolOutcome.ok("written")
        }
        val configStore = io.zer0.muse.tools.ToolConfigStore(context)

        for ((index, decision) in listOf("deny", "withdraw", "approve").withIndex()) {
            configStore.setPolicy("clipboard_write", io.zer0.muse.tools.ToolApprovalPolicy.ASK_EVERY_TIME)
            var streamCount = 0
            val coordinator = AgentStreamCoordinator(
                streamingClient = { _, _, _, _, _ ->
                    if (streamCount++ == 0) {
                        flowOf(
                            ChatStreamEvent.ToolCallDelta(
                                index = 0,
                                id = "clipboard-call-$index",
                                name = "clipboard_write",
                                argumentsDelta = """{"text":"exact sample"}""",
                            ),
                            ChatStreamEvent.Done("tool_calls"),
                        )
                    } else {
                        flowOf(ChatStreamEvent.ContentDelta("完成"), ChatStreamEvent.Done("stop"))
                    }
                },
                publication = publication,
                governor = BotResourceGovernor(),
                dependencies = AgentStreamCoordinatorDependencies(toolRegistry = registry, toolConfigStore = configStore),
            )
            var requested = false
            coordinator.runStreamingTurn(
                identity = AgentTurnIdentity("bot-clipboard", sessionId, "clipboard-request-$index", 1L),
                systemPrompt = "",
                history = emptyList(),
                userText = "Copy text to clipboard",
                assistant = io.zer0.muse.data.assistant.AssistantEntity(id = "bot-clipboard", name = "Clipboard"),
                currentRequestRevision = { 1L },
                onMcpApproval = { request ->
                    requested = true
                    assertEquals(null, request.serverId)
                    assertEquals("clipboard_write", request.toolName)
                    assertTrue(request.argumentsJson.contains("[REDACTED]"))
                    assertFalse(request.argumentsJson.contains("exact sample"))
                    if (decision == "withdraw") {
                        configStore.setPolicy("clipboard_write", io.zer0.muse.tools.ToolApprovalPolicy.ALWAYS_DENY)
                    }
                    decision != "deny"
                },
            )
            assertTrue(requested)
            assertEquals(if (decision == "approve") listOf("exact sample") else emptyList<String>(), writes)
        }
    }

    @Test
    fun `foreground MCP rejection and timeout never invoke the tool`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sessionId = sessions.createAgentSession("bot-denial")
        var invocationCount = 0
        val registry = io.zer0.muse.tools.ToolRegistry(context)
        registry.register(
            io.zer0.muse.tools.ToolRegistry.ToolDef(
                name = "mcp_server-2__mutate",
                description = "[MCP server=server-2 tool=mutate] Change a record",
                parameters = emptyMap(),
                category = "mcp",
                riskLevel = io.zer0.muse.tools.ToolRiskLevel.NORMAL,
            ),
        ) {
            invocationCount++
            "changed"
        }
        val configStore = io.zer0.muse.tools.ToolConfigStore(context).also {
            it.setPolicy("mcp_server-2__mutate", io.zer0.muse.tools.ToolApprovalPolicy.ASK_EVERY_TIME)
        }

        suspend fun runCall(timeoutMs: Long, callback: suspend (AgentStreamCoordinator.ForegroundMcpApproval) -> Boolean) {
            val coordinator = AgentStreamCoordinator(
                streamingClient = { _, _, _, _, _ ->
                    flowOf(
                        ChatStreamEvent.ToolCallDelta(
                            index = 0,
                            id = "call-denied",
                            name = "mcp_server-2__mutate",
                            argumentsDelta = "{}",
                        ),
                        ChatStreamEvent.Done("tool_calls"),
                    )
                },
                publication = publication,
                governor = BotResourceGovernor(),
                dependencies = AgentStreamCoordinatorDependencies(
                    toolRegistry = registry,
                    toolConfigStore = configStore,
                    foregroundMcpApprovalTimeoutMs = timeoutMs,
                ),
            )
            coordinator.runStreamingTurn(
                identity = AgentTurnIdentity("bot-denial", sessionId, "approval-denial-${System.nanoTime()}", 1L),
                systemPrompt = "",
                history = emptyList(),
                userText = "Change this",
                assistant = io.zer0.muse.data.assistant.AssistantEntity(
                    id = "bot-denial",
                    name = "Denial",
                    mcpServerIdsJson = """["server-2"]""",
                ),
                currentRequestRevision = { 1L },
                onMcpApproval = callback,
            )
        }

        var approvalCount = 0
        runCall(timeoutMs = 1_000) {
            approvalCount++
            false
        }
        runCall(timeoutMs = 50) {
            approvalCount++
            kotlinx.coroutines.awaitCancellation()
        }

        assertEquals(2, approvalCount)
        assertEquals(0, invocationCount)
    }
}
