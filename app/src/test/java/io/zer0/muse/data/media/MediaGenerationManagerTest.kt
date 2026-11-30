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
import io.zer0.ai.video.VideoTaskReference
import io.zer0.common.AppJson
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.session.MuseDb
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
            models = listOf(Model(id = "gpt-image-1", name = "GPT Image", providerId = "p_img")),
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
