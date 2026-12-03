package io.zer0.muse.tools

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 系统写操作的**结果合同**（对比清单 P1-01）。
 *
 * 原来的三种假成功：亮度忽略 `putInt` 的返回值、音量回的是"请求值"、手电只记内存。
 * 这里守住的规则只有一句：**没确认生效就不能说设置成功**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "zh-rCN")
class SystemWriteContractTest {

    private lateinit var context: Context
    private lateinit var tools: SystemToolsImpl

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tools = SystemToolsImpl(context) { true }
    }

    private fun brightness(): Int = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)

    @Test
    fun `brightness write is verified by reading back and shows before and after`() = runBlocking {
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 100)

        val result = tools.execSetBrightness(mapOf("value" to "200"))
        val text = result.content

        assertEquals("写入必须真的落到系统设置里", 200, brightness())
        assertFalse(result.isError)
        assertTrue("要说清已确认生效: $text", text.contains("已确认生效"))
        assertTrue("要给出原值与现值: $text", text.contains("100") && text.contains("200"))
    }

    @Test
    fun `auto brightness confirms the mode actually switched`() = runBlocking {
        val result = tools.execSetBrightness(mapOf("auto" to "true"))

        val mode = Settings.System.getInt(
            context.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            -1,
        )
        assertEquals(Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC, mode)
        assertFalse(result.isError)
        assertTrue(result.content.contains("已确认生效"))
    }

    @Test
    fun `brightness without value is a parameter error not a success`() = runBlocking {
        val result = tools.execSetBrightness(emptyMap())
        val text = result.content

        assertTrue("缺参数要明确报错: $text", text.contains("缺少参数"))
        assertTrue(result.isError)
        assertTrue("不能出现成功措辞: $text", !text.contains("已确认生效"))
    }

    @Test
    fun `volume reports the read back value rather than the requested index`() = runBlocking {
        val result = tools.execSetVolume(mapOf("stream" to "music", "value" to "5"))
        val text = result.content

        val am = context.getSystemService(AudioManager::class.java)
        val actual = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        // 关键：说"已确认生效"就必须真的等于目标值；否则必须说未生效
        if (text.contains("已确认生效")) {
            assertFalse(result.isError)
            assertEquals("声称生效时读回值必须等于目标", 5, actual)
        } else {
            assertTrue(result.isError)
            assertTrue("不能既不确认也不说明: $text", text.contains("未生效"))
        }
    }

    @Test
    fun `volume percent is converted then verified`() = runBlocking {
        val result = tools.execSetVolume(mapOf("stream" to "music", "value" to "50", "percent" to "true"))
        val text = result.content

        val am = context.getSystemService(AudioManager::class.java)
        val min = am.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (text.contains("已确认生效")) {
            assertFalse(result.isError)
            assertEquals(min + (max - min) / 2, am.getStreamVolume(AudioManager.STREAM_MUSIC))
        } else {
            assertTrue(result.isError)
            assertTrue(text.contains("未生效"))
        }
    }

    @Test
    fun `volume without value is a parameter error`() = runBlocking {
        val result = tools.execSetVolume(mapOf("stream" to "music"))

        assertTrue(result.isError)
        assertTrue(result.content.contains("缺少参数"))
    }

    @Test
    fun `unauthorized brightness writes preserve value and mode`() = runBlocking {
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 94)
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 1)

        val result = SystemToolsImpl(context) { false }.execSetBrightness(mapOf("value" to "21"))
        assertTrue(result.isError)
        assertEquals("write_settings_required", result.details["errorType"])
        assertEquals(94, brightness())
        assertEquals(1, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE))
    }

    @Test
    fun `a requested manual brightness verifies both mode and value`() = runBlocking {
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 94)
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 1)

        val result = tools.execSetBrightness(mapOf("value" to "40"))
        assertFalse(result.isError)
        assertEquals(40, brightness())
        assertEquals(0, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE))
        assertEquals(0, result.details["mode"])
    }

    @Test
    fun `volume reports fixed policy and a readback mismatch as errors`() = runBlocking {
        val stream = AudioManager.STREAM_VOICE_CALL
        val audio = mockk<AudioManager>(relaxUnitFun = true)
        val wrapped = object : ContextWrapper(context) {
            override fun getSystemService(name: String): AudioManager? =
                audio.takeIf { name == Context.AUDIO_SERVICE }
        }
        val impl = SystemToolsImpl(wrapped)
        every { audio.getStreamMinVolume(stream) } returns 2
        every { audio.getStreamMaxVolume(stream) } returns 10
        every { audio.getStreamVolume(stream) } returns 7
        every { audio.isVolumeFixed } returns true
        val args = mapOf("stream" to "call", "value" to "50", "percent" to "true")
        assertEquals("volume_fixed", impl.execSetVolume(args).details["errorType"])
        verify(exactly = 0) { audio.setStreamVolume(any(), any(), any()) }

        every { audio.isVolumeFixed } returns false
        val mismatch = impl.execSetVolume(args)
        assertTrue(mismatch.isError)
        assertEquals("volume_not_applied", mismatch.details["errorType"])
        assertEquals(7, mismatch.details["index"])
        verify(exactly = 1) { audio.setStreamVolume(stream, 6, AudioManager.FLAG_SHOW_UI) }
        assertEquals("invalid_arguments", impl.execSetVolume(args + ("stream" to "unknown")).details["errorType"])
    }

    @Test
    fun `flashlight never claims a state it could not observe`() = runBlocking {
        // Robolectric 没有相机（返回"无可用相机"），这本身就是"没观察到"的一种；
        // 关键是任何分支都不能凭空说"已确认生效"。
        val status = tools.execToggleFlashlight(mapOf("action" to "status"))

        assertTrue(
            "状态要么来自系统，要么明确不可知: $status",
            status.contains("未知") || status.contains("无可用相机") || status.contains("不支持") ||
                status.contains("是") || status.contains("否"),
        )
        if (status.contains("无可用相机") || status.contains("不支持")) {
            assertTrue("不能在没有相机时声称状态: $status", !status.contains("已确认生效"))
        }
    }

    @Test
    fun `flashlight on does not claim confirmation without a system report`() = runBlocking {
        val text = tools.execToggleFlashlight(mapOf("action" to "on"))

        assertTrue(
            "要么确认生效，要么明确未确认（或环境不可用）: $text",
            text.contains("已确认生效") || text.contains("未确认生效") ||
                text.contains("无可用相机") || text.contains("不支持"),
        )
    }

    @Test
    fun `torch suffix only says verified when the system state matches`() {
        // 这条是纯规则：没有相机也能验，避免"只能靠人读代码相信"
        assertEquals(
            io.zer0.muse.R.string.tool_write_verified,
            tools.torchResultSuffixRes(desired = true, actual = true),
        )
        assertEquals(
            io.zer0.muse.R.string.tool_write_unverified,
            tools.torchResultSuffixRes(desired = true, actual = false),
        )
        assertEquals(
            "系统没回报时不能说已确认",
            io.zer0.muse.R.string.tool_write_unverified,
            tools.torchResultSuffixRes(desired = true, actual = null),
        )
        assertEquals(
            io.zer0.muse.R.string.tool_write_verified,
            tools.torchResultSuffixRes(desired = false, actual = false),
        )
    }
}
