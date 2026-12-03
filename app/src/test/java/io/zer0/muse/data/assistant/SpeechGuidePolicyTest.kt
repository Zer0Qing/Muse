package io.zer0.muse.data.assistant

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class SpeechGuidePolicyTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    @After
    fun reset() {
        SpeechGuideStore.resetForTests()
        File(context.filesDir, SpeechGuideStore.FILE_NAME).delete()
    }

    @Test
    fun guideIsEnabledWhenNoPreferenceExists() = runTest {
        val style = SpeechGuideStore.of(context).style()
        assertEquals(SpeechGuideStyle.CONVERSATIONAL, style)
        assertTrue(SpeechGuidePolicy.instruction(style).isNotBlank())
    }

    @Test
    fun explicitOffSurvivesReload() = runTest {
        val store = SpeechGuideStore.of(context)
        assertTrue(store.set(SpeechGuideStyle.OFF).isSuccess)
        SpeechGuideStore.resetForTests()
        val style = SpeechGuideStore.of(context).style()
        assertEquals(SpeechGuideStyle.OFF, style)
        assertEquals("", SpeechGuidePolicy.instruction(style))
    }
}
