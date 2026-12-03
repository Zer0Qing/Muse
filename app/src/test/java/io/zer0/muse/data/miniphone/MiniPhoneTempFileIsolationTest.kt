package io.zer0.muse.data.miniphone

import io.mockk.CapturingSlot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.assistant.AssistantRepository
import io.zer0.muse.data.moment.MiniContextBuilder
import io.zer0.muse.ui.speech.TtsSynthResult
import io.zer0.muse.ui.speech.VoiceMessageArchiver
import io.zer0.muse.ui.speech.VoiceSynthesizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * M18：语音临时文件回归直接调用生产清理路径。
 *
 * 每个用例独占 cacheDir，合成成功、失败与协程取消都从
 * [AppMiniPhoneHost.synthesizeVoice] 进入；断言临时文件由生产 finally 清掉。
 */
class MiniPhoneTempFileIsolationTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `合成成功时生产路径删除本用例临时文件`() = runBlocking {
        val fixture = fixture("success", TtsSynthResult.Success)

        val result = fixture.host.synthesizeVoice("晚安", null)

        assertEquals("voice://persisted", result?.first)
        assertTempCleaned(fixture)
        coVerify(exactly = 1) { fixture.store.persist(any(), any()) }
    }

    @Test
    fun `合成失败时生产路径删除本用例临时文件且不落盘`() = runBlocking {
        val fixture = fixture("failure", TtsSynthResult.Failure("合成失败"))

        val result = fixture.host.synthesizeVoice("晚安", null)

        assertNull(result)
        assertTempCleaned(fixture)
        coVerify(exactly = 0) { fixture.store.persist(any(), any()) }
    }

    @Test
    fun `取消时生产路径删除本用例临时文件`() = runBlocking {
        val fixture = fixture("cancel", cancel = true)

        val result = runCatching { fixture.host.synthesizeVoice("晚安", null) }

        assertTrue("取消必须原样抛出", result.exceptionOrNull() is CancellationException)
        assertTempCleaned(fixture)
    }

    @Test
    fun `并发用例各自删除自己的临时文件`() = runBlocking {
        val firstReady = CompletableDeferred<Unit>()
        val secondReady = CompletableDeferred<Unit>()
        val first = fixture("parallel-1", TtsSynthResult.Success) {
            firstReady.complete(Unit)
            secondReady.await()
        }
        val second = fixture("parallel-2", TtsSynthResult.Success) {
            secondReady.complete(Unit)
            firstReady.await()
        }

        val results = listOf(first, second).map { item ->
            async { item.host.synthesizeVoice("晚安", null) }
        }.awaitAll()

        assertEquals(listOf("voice://persisted", "voice://persisted"), results.map { it?.first })

        assertTempCleaned(first)
        assertTempCleaned(second)
        assertFalse("并发用例不得共用目录", first.cache.absolutePath == second.cache.absolutePath)
    }

    private fun assertTempCleaned(fixture: VoiceFixture) {
        assertTrue("生产路径必须写下临时文件", fixture.fileSlot.isCaptured)
        val temp = fixture.fileSlot.captured
        assertEquals(fixture.cache.absolutePath, temp.parentFile?.absolutePath)
        assertFalse("临时文件必须由生产 finally 删除: ${temp.name}", temp.exists())
        assertEquals(
            "用例目录不得残留",
            emptyList<File>(),
            fixture.cache.listFiles()?.toList().orEmpty(),
        )
    }

    private fun fixture(
        name: String,
        outcome: TtsSynthResult? = null,
        cancel: Boolean = false,
        afterWrite: suspend () -> Unit = {},
    ): VoiceFixture {
        val cache = temporaryFolder.newFolder(name).also {
            assertTrue("用例目录必须为空起点", it.listFiles().isNullOrEmpty())
        }
        val synthesizer = mockk<VoiceSynthesizer>()
        val store = mockk<VoiceMessageArchiver>(relaxed = true)
        val fileSlot = slot<File>()
        coEvery { synthesizer.synthesizeTo(any(), capture(fileSlot), any()) } coAnswers {
            fileSlot.captured.writeBytes(ByteArray(64))
            afterWrite()
            if (cancel) throw CancellationException("任务取消")
            outcome ?: error("fixture 必须给出合成结果")
        }
        coEvery { store.persist(any(), any()) } returns "voice://persisted"
        every { store.probeDurationMs(any()) } returns 0L
        return VoiceFixture(
            cache = cache,
            store = store,
            fileSlot = fileSlot,
            host = host(cache, synthesizer, store),
        )
    }

    private fun host(
        cacheDir: File,
        synthesizer: VoiceSynthesizer,
        store: VoiceMessageArchiver,
    ): AppMiniPhoneHost = AppMiniPhoneHost(
        assistantRepository = mockk<AssistantRepository>(relaxed = true),
        settingsRepository = mockk<SettingsRepository>(relaxed = true),
        textGenerator = mockk(relaxed = true),
        contextBuilder = mockk<MiniContextBuilder>(relaxed = true),
        toolTurnRunner = mockk(relaxed = true),
        voiceSynthesizer = synthesizer,
        voiceStore = store,
        cacheDir = cacheDir,
    )

    private data class VoiceFixture(
        val cache: File,
        val store: VoiceMessageArchiver,
        val fileSlot: CapturingSlot<File>,
        val host: AppMiniPhoneHost,
    )
}
