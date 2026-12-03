package io.zer0.muse.data.media

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.ProviderType
import io.zer0.ai.image.ImageService
import io.zer0.ai.video.VideoGenerationService
import io.zer0.ai.video.VideoGenRequest
import io.zer0.ai.video.VideoTaskReference
import io.zer0.common.AppJson
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.session.MuseDb
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Unit tests for [MediaGenerationManager] lifecycle: submission, local persistence, cancellation, and startup recovery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaGenerationManagerTest {

    private lateinit var context: Context
    private lateinit var db: MuseDb
    private lateinit var dao: MediaGenDao
    private lateinit var storage: MediaAssetStorage

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, MuseDb::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.mediaGenDao()
        storage = MediaAssetStorage(context, OkHttpClient())
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "media_studio").deleteRecursively()
    }

    @Test
    fun referenceVideoRecoveryRequiresTheOriginalUntilItsCacheIsReadable() {
        val reference = File(context.cacheDir, "video-recovery-reference.png")
        reference.delete()
        val request = StudioVideoRequest("fixture", "provider", "model", submissionPending = false, requiresOriginalReferences = true)
        val task = MediaGenTaskEntity(
            id = "reference-recovery", kind = MediaGenTaskEntity.KIND_VIDEO, status = MediaGenTaskEntity.STATUS_FAILED,
            prompt = "fixture", providerId = "provider", modelId = "model",
            paramsJson = AppJson.encodeToString(StudioVideoRequest.serializer(), request),
            referenceImagePath = reference.absolutePath, createdAt = 1L, updatedAt = 1L,
        )
        assertEquals(MediaTaskRecovery.REFERENCES_REQUIRED, mediaTaskRecovery(task))
        val legacyRequest = request.copy(requiresOriginalReferences = false)
        assertEquals(MediaTaskRecovery.REFERENCES_REQUIRED, mediaTaskRecovery(task.copy(
            paramsJson = AppJson.encodeToString(StudioVideoRequest.serializer(), legacyRequest),
        )))
        reference.writeBytes(byteArrayOf(1))
        try {
            assertEquals(MediaTaskRecovery.RETRY, mediaTaskRecovery(task))
        } finally { reference.delete() }
    }

    @Test
    fun `uncertain video submission cannot be retried automatically`() = runBlocking {
        val now = System.currentTimeMillis()
        val request = StudioVideoRequest("prompt", "p_vid", "model", submissionPending = true)
        dao.upsertTask(
            MediaGenTaskEntity(
                id = "unknown", kind = MediaGenTaskEntity.KIND_VIDEO, status = MediaGenTaskEntity.STATUS_RUNNING,
                prompt = request.prompt, providerId = request.providerId, modelId = request.modelId,
                paramsJson = AppJson.encodeToString(StudioVideoRequest.serializer(), request), createdAt = now, updatedAt = now,
            ),
        )
        val videoService: VideoGenerationService = mockk()
        val manager = MediaGenerationManager(context, dao, storage, mockk(relaxed = true), mockk(relaxed = true), videoService)

        assertNull(manager.retryTask("unknown"))
        assertTrue(isVideoSubmissionUncertain(requireNotNull(dao.getTaskById("unknown"))))
        coVerify(exactly = 0) { videoService.generateVideo(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `legacy or unreadable video task without a remote identity is treated as uncertain`() = runBlocking {
        val now = System.currentTimeMillis()
        val legacy = MediaGenTaskEntity(
            id = "legacy", kind = MediaGenTaskEntity.KIND_VIDEO, status = MediaGenTaskEntity.STATUS_FAILED,
            prompt = "prompt", providerId = "p_vid", modelId = "model",
            paramsJson = """{"prompt":"prompt","providerId":"p_vid","modelId":"model"}""",
            createdAt = now, updatedAt = now,
        )
        assertTrue(isVideoSubmissionUncertain(legacy))
        assertTrue(isVideoSubmissionUncertain(legacy.copy(paramsJson = "invalid")))
        dao.upsertTask(legacy)
        val videoService: VideoGenerationService = mockk()
        val manager = MediaGenerationManager(context, dao, storage, mockk(relaxed = true), mockk(relaxed = true), videoService)

        assertNull(manager.retryTask(legacy.id))
        coVerify(exactly = 0) { videoService.generateVideo(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `saved video task survives manager recreation`() = runBlocking {
        val reference = VideoTaskReference("remote-2", "provider", "fingerprint", "https://example.com", null)
        val settings: SettingsRepository = mockk(relaxed = true)
        val videoService: VideoGenerationService = mockk()
        coEvery { settings.getProviderById("p_vid") } returns ProviderConfig(
            id = "p_vid", displayName = "Vid", type = ProviderType.OPENAI, apiKey = "key",
        )
        coEvery { videoService.generateVideo(any(), any(), any(), any(), any()) } coAnswers {
            arg<suspend (VideoTaskReference) -> Unit>(4).invoke(reference)
            Result.failure(IllegalStateException("interrupted"))
        }
        coEvery { videoService.resumeVideo(any(), any(), any(), any(), any()) } returns Result.failure(IllegalStateException("offline"))
        val first = MediaGenerationManager(context, dao, storage, settings, mockk(relaxed = true), videoService)
        val taskId = first.submitVideoTask(StudioVideoRequest("prompt", "p_vid", "model"))
        repeat(100) {
            if (dao.getTaskById(taskId)?.status == MediaGenTaskEntity.STATUS_RUNNING) delay(20)
        }
        val saved = requireNotNull(dao.getTaskById(taskId))
        assertEquals(reference, AppJson.decodeFromString(StudioVideoRequest.serializer(), saved.paramsJson).remoteTask)

        val second = MediaGenerationManager(context, dao, storage, settings, mockk(relaxed = true), videoService)
        assertEquals(taskId, second.retryTask(taskId))
        repeat(100) {
            if (dao.getTaskById(taskId)?.status == MediaGenTaskEntity.STATUS_RUNNING) delay(20)
        }
        coVerify(exactly = 1) { videoService.generateVideo(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { videoService.resumeVideo(any(), any(), reference, any(), any()) }
    }

    @Test
    fun `retry queries saved video task without submitting another`() = runBlocking {
        val now = System.currentTimeMillis()
        val reference = VideoTaskReference("remote-1", "provider", "fingerprint", "https://example.com", null)
        val request = StudioVideoRequest("prompt", "p_vid", "model", remoteTask = reference)
        dao.upsertTask(
            MediaGenTaskEntity(
                id = "local-1", kind = MediaGenTaskEntity.KIND_VIDEO, status = MediaGenTaskEntity.STATUS_FAILED,
                prompt = request.prompt, providerId = request.providerId, modelId = request.modelId,
                paramsJson = AppJson.encodeToString(StudioVideoRequest.serializer(), request), createdAt = now, updatedAt = now,
            ),
        )
        val settings: SettingsRepository = mockk(relaxed = true)
        val videoService: VideoGenerationService = mockk()
        coEvery { settings.getProviderById("p_vid") } returns ProviderConfig(
            id = "p_vid", displayName = "Vid", type = ProviderType.OPENAI, apiKey = "key",
        )
        coEvery { videoService.resumeVideo(any(), any(), any(), any(), any()) } returns Result.failure(IllegalStateException("offline"))
        val manager = MediaGenerationManager(context, dao, storage, settings, mockk(relaxed = true), videoService)

        assertEquals("local-1", manager.retryTask("local-1"))
        repeat(50) {
            if (dao.getTaskById("local-1")?.status != MediaGenTaskEntity.STATUS_RUNNING) return@repeat
            delay(20)
        }
        coVerify(exactly = 1) { videoService.resumeVideo(any(), any(), reference, any(), any()) }
        coVerify(exactly = 0) { videoService.generateVideo(any(), any(), any(), any(), any()) }
        assertEquals(MediaGenTaskEntity.STATUS_FAILED, dao.getTaskById("local-1")?.status)
    }

    @Test
    fun `video completion stores asset only while task is running`() = runBlocking {
        val now = System.currentTimeMillis()
        val task = MediaGenTaskEntity(
            id = "atomic-video", kind = MediaGenTaskEntity.KIND_VIDEO, status = MediaGenTaskEntity.STATUS_RUNNING,
            prompt = "prompt", providerId = "provider", modelId = "model", createdAt = now, updatedAt = now,
        )
        val asset = MediaGenAssetEntity(
            id = "asset", taskId = task.id, kind = task.kind, localPath = "video.mp4",
            mimeType = "video/mp4", prompt = task.prompt, providerId = task.providerId,
            modelId = task.modelId, createdAt = now,
        )
        dao.upsertTask(task)
        dao.finishRunningTask(task.id, MediaGenTaskEntity.STATUS_CANCELLED, null, now)

        assertEquals(false, dao.finishRunningTaskWithAssets(task.id, listOf(asset), now))
        assertEquals(MediaGenTaskEntity.STATUS_CANCELLED, dao.getTaskById(task.id)?.status)
        assertTrue(dao.getAllAssets().isEmpty())

        dao.upsertTask(task)
        assertEquals(true, dao.finishRunningTaskWithAssets(task.id, listOf(asset), now))
        assertEquals(MediaGenTaskEntity.STATUS_SUCCEEDED, dao.getTaskById(task.id)?.status)
        assertEquals(listOf(asset.id), dao.getAllAssets().map { it.id })
        assertEquals(0, dao.finishRunningTask(task.id, MediaGenTaskEntity.STATUS_CANCELLED, null, now))
    }

    @Test
    fun `retry after download failure uses saved video URL without querying or resubmitting`() = runBlocking {
        val now = System.currentTimeMillis()
        val videoUrl = "https://example.com/video.mp4"
        val request = StudioVideoRequest("prompt", "p_vid", "model", resultUrl = videoUrl)
        dao.upsertTask(
            MediaGenTaskEntity(
                id = "download-failed", kind = MediaGenTaskEntity.KIND_VIDEO, status = MediaGenTaskEntity.STATUS_FAILED,
                prompt = request.prompt, providerId = request.providerId, modelId = request.modelId,
                paramsJson = AppJson.encodeToString(StudioVideoRequest.serializer(), request), createdAt = now, updatedAt = now,
            ),
        )
        val settings: SettingsRepository = mockk(relaxed = true)
        val videoService: VideoGenerationService = mockk()
        val download: MediaAssetStorage = mockk()
        coEvery { download.persistVideo(videoUrl, any()) } returns
            StoredMediaFile(localPath = "video.mp4", mimeType = "video/mp4")
        val manager = MediaGenerationManager(context, dao, download, settings, mockk(relaxed = true), videoService)

        assertEquals("download-failed", manager.retryTask("download-failed"))
        withTimeout(5_000) {
            while (dao.getTaskById("download-failed")?.status == MediaGenTaskEntity.STATUS_RUNNING) delay(20)
        }
        assertEquals(MediaGenTaskEntity.STATUS_SUCCEEDED, dao.getTaskById("download-failed")?.status)
        assertEquals(1, dao.getAllAssets().size)
        coVerify(exactly = 0) { settings.getProviderById(any()) }
        coVerify(exactly = 0) { videoService.generateVideo(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { videoService.resumeVideo(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `refreshing an expired download link uses the original remote task`() = runBlocking {
        val now = System.currentTimeMillis()
        val oldUrl = "https://example.com/expired.mp4"
        val newUrl = "https://example.com/renewed.mp4"
        val reference = VideoTaskReference("remote-id", "provider", "fingerprint", "https://example.com", null)
        val request = StudioVideoRequest("prompt", "p_vid", "model", remoteTask = reference, resultUrl = oldUrl)
        val task = MediaGenTaskEntity(
            id = "expired", kind = MediaGenTaskEntity.KIND_VIDEO, status = MediaGenTaskEntity.STATUS_FAILED,
            prompt = request.prompt, providerId = request.providerId, modelId = request.modelId,
            paramsJson = AppJson.encodeToString(StudioVideoRequest.serializer(), request), createdAt = now, updatedAt = now,
        )
        dao.upsertTask(task)
        val settings: SettingsRepository = mockk()
        coEvery { settings.getProviderById("p_vid") } returns ProviderConfig(
            id = "p_vid", displayName = "Vid", type = ProviderType.OPENAI, apiKey = "key",
        )
        val videoService: VideoGenerationService = mockk()
        coEvery { videoService.resumeVideo(any(), any(), reference, any(), any()) } returns Result.success(newUrl)
        val download: MediaAssetStorage = mockk()
        coEvery { download.persistVideo(newUrl, any()) } returns
            StoredMediaFile(localPath = "renewed.mp4", mimeType = "video/mp4")
        val manager = MediaGenerationManager(context, dao, download, settings, mockk(relaxed = true), videoService)

        assertEquals(task.id, manager.retryTask(task.id, refreshVideoLink = true))
        withTimeout(5_000) {
            while (dao.getTaskById(task.id)?.status == MediaGenTaskEntity.STATUS_RUNNING) delay(20)
        }
        val saved = requireNotNull(dao.getTaskById(task.id))
        val savedRequest = AppJson.decodeFromString(StudioVideoRequest.serializer(), saved.paramsJson)
        assertEquals(MediaGenTaskEntity.STATUS_SUCCEEDED, saved.status)
        assertEquals(newUrl, savedRequest.resultUrl)
        assertEquals(reference, savedRequest.remoteTask)
        assertEquals(newUrl, dao.getAllAssets().single().remoteUrl)
        coVerify(exactly = 0) { download.persistVideo(oldUrl, any()) }
        coVerify(exactly = 0) { videoService.generateVideo(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `tool video with a failed download keeps a task that only retries the download`() = runBlocking {
        val videoUrl = "https://example.com/tool-result.mp4"
        val settings: SettingsRepository = mockk()
        val videoService: VideoGenerationService = mockk()
        val download: MediaAssetStorage = mockk()
        coEvery { download.persistVideo(videoUrl, any()) } returnsMany listOf(
            null,
            StoredMediaFile(localPath = "tool-result.mp4", mimeType = "video/mp4"),
        )
        val manager = MediaGenerationManager(context, dao, download, settings, mockk(relaxed = true), videoService)

        assertEquals(videoUrl, manager.recordExternalVideoResult("prompt", "provider", "model", videoUrl))
        val task = dao.getAllTasks().single()
        assertEquals(MediaGenTaskEntity.SOURCE_TOOL, task.source)
        assertEquals(MediaGenTaskEntity.STATUS_FAILED, task.status)
        assertEquals(MediaTaskRecovery.DOWNLOAD_VIDEO, mediaTaskRecovery(task))
        assertTrue(dao.getAllAssets().isEmpty())

        assertEquals(task.id, manager.retryTask(task.id))
        withTimeout(5_000) {
            while (dao.getTaskById(task.id)?.status == MediaGenTaskEntity.STATUS_RUNNING) delay(20)
        }
        assertEquals(MediaGenTaskEntity.STATUS_SUCCEEDED, dao.getTaskById(task.id)?.status)
        assertEquals(task.id, dao.getAllAssets().single().taskId)
        assertNull(manager.retryTask(task.id))
        coVerify(exactly = 2) { download.persistVideo(videoUrl, any()) }
        coVerify(exactly = 0) { settings.getProviderById(any()) }
        coVerify(exactly = 0) { videoService.generateVideo(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { videoService.resumeVideo(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `chat video saves the task before polling and resumes it with the same local id`() = runBlocking {
        val provider = ProviderConfig(id = "chat-provider", displayName = "Video", type = ProviderType.OPENAI, apiKey = "key")
        val reference = VideoTaskReference("remote", "adapter", "fingerprint", "https://example.com", null)
        val sourceRequest = VideoGenRequest(
            "chat request", "model", duration = 10, resolution = "1080p", aspectRatio = "9:16",
            referenceImages = listOf("https://example.com/reference-1.png", "https://example.com/reference-2.png"),
        )
        val settings: SettingsRepository = mockk()
        coEvery { settings.getProviderById(provider.id) } returns provider
        val service: VideoGenerationService = mockk()
        coEvery { service.generateVideo(provider, sourceRequest, any(), any(), any()) } coAnswers {
            val running = dao.getAllTasks().single()
            assertEquals(MediaGenTaskEntity.SOURCE_TOOL, running.source)
            val request = AppJson.decodeFromString(StudioVideoRequest.serializer(), running.paramsJson)
            assertEquals(true, request.submissionPending)
            assertEquals(10, request.duration)
            assertTrue(sourceRequest.referenceImages.none { running.paramsJson.contains(it) })
            arg<suspend (VideoTaskReference) -> Unit>(4).invoke(reference)
            Result.failure(IllegalStateException("offline"))
        }
        val videoUrl = "https://example.com/ready.mp4"
        coEvery { service.resumeVideo(provider, any(), reference, any(), any()) } returns Result.success(videoUrl)
        val download: MediaAssetStorage = mockk()
        coEvery { download.persistVideo(videoUrl, any()) } returns StoredMediaFile("ready.mp4", mimeType = "video/mp4")

        val first = MediaGenerationManager(context, dao, download, settings, mockk(relaxed = true), service)
        val result = first.generateToolVideo(provider, sourceRequest)
        assertEquals(MediaTaskRecovery.QUERY_VIDEO, result.recovery)
        assertNull(result.localUri)
        val reopened = MediaGenerationManager(context, dao, download, settings, mockk(relaxed = true), service)
        assertEquals(result.taskId, reopened.retryTask(result.taskId))
        val found = withTimeout(5_000) {
            reopened.observeTaskWithAssets(result.taskId).first { it?.task?.status == MediaGenTaskEntity.STATUS_SUCCEEDED }
        }
        assertEquals(result.taskId, requireNotNull(found).assets.single().taskId)
        coVerify(exactly = 1) { service.generateVideo(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { service.resumeVideo(provider, any(), reference, any(), any()) }
    }

    @Test
    fun `workflow video resumes the original provider job and rejects a replacement request`() = runBlocking {
        val owner = WorkflowMediaOwner("origin-session", "automation-step")
        val provider = ProviderConfig(id = "workflow-video", displayName = "Video", type = ProviderType.OPENAI)
        val request = VideoGenRequest("workflow clip", "model")
        val reference = VideoTaskReference("remote-workflow", "adapter", "fingerprint", "https://example.com", null)
        val service: VideoGenerationService = mockk()
        coEvery { service.generateVideo(provider, request, any(), any(), any()) } coAnswers {
            assertEquals(MediaGenTaskEntity.SOURCE_WORKFLOW, dao.getAllTasks().single().source)
            arg<suspend (VideoTaskReference) -> Unit>(4).invoke(reference)
            Result.failure(IllegalStateException("offline"))
        }
        val url = "https://example.com/workflow.mp4"
        coEvery { service.resumeVideo(provider, request, reference, any(), any()) } returns Result.success(url)
        val files: MediaAssetStorage = mockk()
        coEvery { files.persistVideo(url, any()) } returns StoredMediaFile("workflow.mp4", mimeType = "video/mp4")
        val first = MediaGenerationManager(context, dao, files, mockk(), mockk(), service)
        assertNull(first.generateWorkflowVideo(owner, provider, request) { false })
        assertTrue(dao.getAllTasks().isEmpty())
        val interrupted = requireNotNull(first.generateWorkflowVideo(owner, provider, request) { true })
        val id = owner.mediaTaskId(MediaGenTaskEntity.KIND_VIDEO)
        assertEquals(id, interrupted.task.id)
        assertTrue(canResumeWorkflowMedia(interrupted.task))

        val reopened = MediaGenerationManager(context, dao, files, mockk(), mockk(), service)
        assertNull(reopened.generateWorkflowVideo(owner, provider, request.copy(prompt = "replacement")) { true })
        val completed = requireNotNull(reopened.generateWorkflowVideo(owner, provider, request) { true })
        assertEquals(id, completed.assets.single().taskId)
        assertEquals(completed, reopened.generateWorkflowVideo(owner, provider, request) { true })
        coVerify(exactly = 1) { service.generateVideo(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { service.resumeVideo(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { files.persistVideo(url, any()) }
    }

    @Test
    fun `dismissing a workflow video with unknown submission does not allow resubmission`() = runBlocking {
        val owner = WorkflowMediaOwner("conversation", "step")
        val provider = ProviderConfig(id = "workflow-video", displayName = "Video", type = ProviderType.OPENAI)
        val request = VideoGenRequest("clip", "model")
        val service: VideoGenerationService = mockk()
        coEvery { service.generateVideo(provider, request, any(), any(), any()) } returns Result.failure(IllegalStateException("uncertain"))
        val manager = MediaGenerationManager(context, dao, storage, mockk(), mockk(), service)
        val first = requireNotNull(manager.generateWorkflowVideo(owner, provider, request) { true })
        assertTrue(isVideoSubmissionUncertain(first.task))
        manager.deleteTask(first.task.id)
        assertTrue(dao.observeAllTasks().first().isEmpty())
        val second = requireNotNull(manager.generateWorkflowVideo(owner, provider, request) { true })
        assertEquals(MediaGenTaskEntity.STATUS_DISMISSED, second.task.status)
        assertNull(manager.retryTask(first.task.id))
        coVerify(exactly = 1) { service.generateVideo(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `stopping chat video retains a late remote reference for later query`() = runBlocking {
        val provider = ProviderConfig(id = "chat-provider", displayName = "Video", type = ProviderType.OPENAI)
        val reference = VideoTaskReference("late-remote", "adapter", "fingerprint", "https://example.com", null)
        val responseStarted = CompletableDeferred<String>()
        val finishResponse = CompletableDeferred<Unit>()
        val service: VideoGenerationService = mockk()
        coEvery { service.generateVideo(any(), any(), any(), any(), any()) } coAnswers {
            val submitted = arg<suspend (VideoTaskReference) -> Unit>(4)
            withContext(NonCancellable) {
                responseStarted.complete(dao.getAllTasks().single().id)
                finishResponse.await()
                submitted(reference)
            }
            Result.failure(IllegalStateException("stopped"))
        }
        val manager = MediaGenerationManager(context, dao, storage, mockk(), mockk(relaxed = true), service)
        val executing = async { manager.generateToolVideo(provider, VideoGenRequest("prompt", "model")) }
        try {
            val taskId = withTimeout(5_000) { responseStarted.await() }
            manager.cancelTask(taskId)
            withTimeout(5_000) {
                manager.observeTaskWithAssets(taskId).first { it?.task?.status == MediaGenTaskEntity.STATUS_CANCELLED }
            }
            finishResponse.complete(Unit)
            val result = withTimeout(5_000) { executing.await() }
            assertEquals(MediaGenTaskEntity.STATUS_CANCELLED, result.status)
            assertEquals(MediaTaskRecovery.QUERY_VIDEO, result.recovery)
            val task = requireNotNull(dao.getTaskById(taskId))
            assertEquals(reference, AppJson.decodeFromString(StudioVideoRequest.serializer(), task.paramsJson).remoteTask)
        } finally {
            finishResponse.complete(Unit)
        }
    }

    @Test
    fun `init marks stale QUEUED and RUNNING tasks as FAILED`() = runBlocking {
        val now = System.currentTimeMillis()
        dao.upsertTask(
            MediaGenTaskEntity(
                id = "stale_1",
                kind = MediaGenTaskEntity.KIND_VIDEO,
                status = MediaGenTaskEntity.STATUS_RUNNING,
                prompt = "stale",
                providerId = "p1",
                modelId = "m1",
                createdAt = now,
                updatedAt = now,
            ),
        )
        MediaGenerationManager(
            context = context,
            dao = dao,
            storage = storage,
            settings = mockk(relaxed = true),
            imageService = mockk(relaxed = true),
            videoGenerationService = mockk(relaxed = true),
        )
        delay(200)
        val restored = dao.getTaskById("stale_1")
        assertNotNull(restored)
        assertEquals(MediaGenTaskEntity.STATUS_FAILED, restored?.status)
    }

    @Test
    fun `submitImageTask persists task, local PNG asset, and toggles favorite`() = runBlocking {
        val settings: SettingsRepository = mockk(relaxed = true)
        val imageService: ImageService = mockk()
        val provider = ProviderConfig(
            id = "p_img",
            displayName = "Img",
            type = ProviderType.OPENAI,
            apiKey = "sk-test",
            // 生产里 providersFlow 会用统一能力注册表补齐输出模态；这里直接给出，
            // 否则显式选择的模型会被判成"不能出图"。
            models = listOf(
                Model(
                    id = "gpt-image-1",
                    name = "GPT Image",
                    providerId = "p_img",
                    outputModalities = setOf("text", "image"),
                ),
            ),
        )
        coEvery { settings.getProviderById("p_img") } returns provider
        val pngBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        coEvery { imageService.generate(any(), any(), any()) } returns listOf("data:image/png;base64,$pngBase64")

        val manager = MediaGenerationManager(
            context = context,
            dao = dao,
            storage = storage,
            settings = settings,
            imageService = imageService,
            videoGenerationService = mockk(relaxed = true),
        )
        val taskId = manager.submitImageTask(
            StudioImageRequest(
                prompt = "minimal pixel",
                providerId = "p_img",
                modelId = "gpt-image-1",
            ),
        )
        // Wait for background IO coroutine completion
        var attempts = 0
        while (dao.getTaskById(taskId)?.status == MediaGenTaskEntity.STATUS_RUNNING && attempts < 50) {
            delay(50)
            attempts++
        }
        val task = dao.getTaskById(taskId)
        assertEquals(MediaGenTaskEntity.STATUS_SUCCEEDED, task?.status)

        val assets = manager.observeAssets().first()
        assertEquals(1, assets.size)
        val asset = assets.first()
        assertTrue(File(asset.localPath).exists())

        manager.toggleFavorite(asset.id)
        assertEquals(true, dao.getAssetById(asset.id)?.favorite)

        manager.deleteAsset(asset.id)
        assertTrue(manager.observeAssets().first().isEmpty())
    }

    @Test
    fun `workflow image reuses one generation and reads only the published asset bytes`() = runBlocking {
        val owner = WorkflowMediaOwner("conversation", "step")
        val provider = ProviderConfig(
            id = "workflow-image", displayName = "Image", type = ProviderType.OPENAI, apiKey = "test-key",
            models = listOf(
                Model(
                    id = "gpt-image-1",
                    name = "Image",
                    providerId = "workflow-image",
                    outputModalities = setOf("text", "image"),
                ),
            ),
        )
        val request = StudioImageRequest("a pixel", provider.id, "gpt-image-1")
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        val imageService: ImageService = mockk()
        val settings: SettingsRepository = mockk()
        coEvery { settings.getProviderById(provider.id) } returns provider
        coEvery { imageService.generate(any(), any(), provider) } returns listOf("data:image/png;base64,$png")
        val manager = MediaGenerationManager(context, dao, storage, settings, imageService, mockk())
        val one = async { manager.generateWorkflowImage(owner, request) { true } }
        val two = async { manager.generateWorkflowImage(owner, request) { true } }
        val first = requireNotNull(one.await())
        assertEquals(first, two.await())
        val asset = first.assets.single()
        val bytes = requireNotNull(manager.readWorkflowAsset(asset, 1_024))
        assertEquals(ReviewedMediaFormat.PNG, bytes.format)
        assertTrue(bytes.bytes.contentEquals(java.util.Base64.getDecoder().decode(png)))
        assertNull(manager.readWorkflowAsset(asset, 4))
        assertNull(manager.readWorkflowAsset(asset.copy(id = "different-asset"), 1_024))
        assertNull(manager.readWorkflowAsset(asset.copy(kind = MediaGenTaskEntity.KIND_VIDEO, mimeType = "video/mp4"), 1_024))
        assertTrue(owner.copy(sessionId = "other").mediaTaskId(MediaGenTaskEntity.KIND_IMAGE) != asset.taskId)
        coVerify(exactly = 1) { imageService.generate(any(), any(), provider) }
    }

    @Test
    fun `cancelTask marks running video task CANCELLED`() = runBlocking {
        val settings: SettingsRepository = mockk(relaxed = true)
        val videoService: VideoGenerationService = mockk()
        val gate = CompletableDeferred<Result<String>>()
        coEvery { settings.getProviderById("p_vid") } returns ProviderConfig(
            id = "p_vid",
            displayName = "Vid",
            type = ProviderType.OPENAI,
            apiKey = "sk-test",
        )
        coEvery { videoService.generateVideo(any(), any(), any(), any(), any()) } coAnswers { gate.await() }

        val manager = MediaGenerationManager(
            context = context,
            dao = dao,
            storage = storage,
            settings = settings,
            imageService = mockk(relaxed = true),
            videoGenerationService = videoService,
        )
        val taskId = manager.submitVideoTask(
            StudioVideoRequest(
                prompt = "flying car",
                providerId = "p_vid",
                modelId = "sora-2",
            ),
        )
        delay(100)
        manager.cancelTask(taskId)
        delay(150)
        assertEquals(MediaGenTaskEntity.STATUS_CANCELLED, dao.getTaskById(taskId)?.status)
    }
}
