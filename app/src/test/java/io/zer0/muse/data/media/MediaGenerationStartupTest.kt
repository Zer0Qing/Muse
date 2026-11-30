package io.zer0.muse.data.media

import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.zer0.ai.image.ImageService
import io.zer0.ai.video.VideoGenerationService
import io.zer0.muse.data.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaGenerationStartupTest {
    @Test
    fun newTaskWaitsUntilInterruptedTasksAreReconciled() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val reconciliation = CompletableDeferred<Unit>()
        val dao = mockk<MediaGenDao>(relaxed = true)
        val context = mockk<Context>()
        every { context.getString(any()) } returns "interrupted"
        coEvery { dao.markRunningTasksInterrupted(any(), any()) } coAnswers { reconciliation.await() }
        val manager = MediaGenerationManager(
            context = context,
            dao = dao,
            storage = mockk<MediaAssetStorage>(relaxed = true),
            settings = mockk<SettingsRepository>(relaxed = true),
            imageService = mockk<ImageService>(relaxed = true),
            videoGenerationService = mockk<VideoGenerationService>(relaxed = true),
            dispatcher = dispatcher,
        )

        val submission = async { manager.submitImageTask(StudioImageRequest("prompt", "provider", "model")) }
        runCurrent()
        assertFalse(submission.isCompleted)
        coVerify(exactly = 0) { dao.upsertTask(any()) }

        reconciliation.complete(Unit)
        runCurrent()
        submission.await()
        coVerify(exactly = 1) { dao.upsertTask(any()) }
    }
}
