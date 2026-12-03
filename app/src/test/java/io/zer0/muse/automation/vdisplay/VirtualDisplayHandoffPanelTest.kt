package io.zer0.muse.automation.vdisplay

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.test.core.app.ApplicationProvider
import io.zer0.muse.R
import io.zer0.muse.automation.ui.VirtualDisplayHandoffPanel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VirtualDisplayHandoffPanelTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun failedFramesBlockInputUntilFreshFrameArrives() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }
        bitmap.recycle()
        val failing = AtomicBoolean(false)
        val successful = AtomicInteger()
        val failures = AtomicInteger()
        val taps = AtomicInteger()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                VirtualDisplayHandoffPanel(
                    displayId = 1, packageName = "fixture", showHandoffActions = false,
                    screenshot = {
                        if (failing.get()) { failures.incrementAndGet(); null }
                        else { successful.incrementAndGet(); bytes }
                    },
                    tap = { _, _ -> taps.incrementAndGet(); true },
                    bringToMain = { true }, onClose = {},
                )
            }
        }
        compose.waitUntil(5_000) { compose.mainClock.advanceTimeBy(100); successful.get() > 0 }
        compose.mainClock.advanceTimeBy(100)
        failing.set(true)
        compose.waitUntil(5_000) { compose.mainClock.advanceTimeBy(100); failures.get() > 0 }
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithText(context.getString(R.string.automation_vdisplay_key_back)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(context.getString(R.string.automation_vdisplay_content_desc))
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(0, taps.get()) }
        val before = successful.get()
        failing.set(false)
        compose.waitUntil(5_000) { compose.mainClock.advanceTimeBy(100); successful.get() > before }
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithText(context.getString(R.string.automation_vdisplay_key_back)).assertIsEnabled()
    }
}
