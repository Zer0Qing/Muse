package io.zer0.muse.ui.assist

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import io.zer0.muse.intent.hasExternalShareGrant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SharedScreenImageRequestTest {
    private val image = Uri.parse("content://fixture/image")

    @Test
    fun `same URI in extra and clip represents one image`() {
        val intent = Intent(Intent.ACTION_SEND).setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, image)
            .putExtra(Intent.EXTRA_TEXT, "caption")
            .apply { clipData = ClipData.newRawUri("image", image) }

        assertEquals(SharedScreenImageRequest(image, "caption"), SharedScreenImageRequest.parse(intent))
    }

    @Test
    fun `caption stays within screen context budget`() {
        val intent = Intent(Intent.ACTION_SEND).setType("image/*")
            .putExtra(Intent.EXTRA_TEXT, "x".repeat(AssistHandoff.MAX_TEXT_CHARS + 1))
            .apply { clipData = ClipData.newRawUri("image", image) }

        assertEquals(AssistHandoff.MAX_TEXT_CHARS, SharedScreenImageRequest.parse(intent)?.caption?.length)
    }

    @Test
    fun `different stream and clip URIs are not silently reduced to one`() {
        val intent = Intent(Intent.ACTION_SEND).setType("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, image)
            .apply { clipData = ClipData.newRawUri("image", Uri.parse("content://fixture/another")) }

        assertNull(SharedScreenImageRequest.parse(intent))
    }

    @Test
    fun `file and network URIs are rejected`() {
        val intent = Intent(Intent.ACTION_SEND).setType("image/jpeg")
        listOf("file:///fixture/file.jpg", "https://example.test/image.jpg").forEach { raw ->
            intent.putExtra(Intent.EXTRA_STREAM, Uri.parse(raw))
            assertNull(SharedScreenImageRequest.parse(intent))
        }
    }

    @Test
    fun `file import and multi share remain separate entry points`() {
        val intent = Intent(Intent.ACTION_SEND).setType("application/pdf")
            .putExtra(Intent.EXTRA_STREAM, image)
        assertNull(SharedScreenImageRequest.parse(intent))
        intent.action = Intent.ACTION_SEND_MULTIPLE
        intent.type = "image/png"
        assertNull(SharedScreenImageRequest.parse(intent))
    }

    @Test
    fun `shared image access requires a read grant and an external provider`() {
        val context = mockk<Context>()
        val packages = mockk<PackageManager>()
        every { context.packageManager } returns packages
        every { context.packageName } returns "io.zer0.muse"
        every { packages.resolveContentProvider("fixture", 0) } returns ProviderInfo().apply { packageName = "other.app" }
        every { context.checkUriPermission(image, any(), any(), Intent.FLAG_GRANT_READ_URI_PERMISSION) } returns
            PackageManager.PERMISSION_DENIED
        assertFalse(context.hasExternalShareGrant(image))

        every { context.checkUriPermission(image, any(), any(), Intent.FLAG_GRANT_READ_URI_PERMISSION) } returns
            PackageManager.PERMISSION_GRANTED
        assertTrue(context.hasExternalShareGrant(image))

        every { packages.resolveContentProvider("fixture", 0) } returns ProviderInfo().apply { packageName = "io.zer0.muse" }
        assertFalse(context.hasExternalShareGrant(image))
    }
}
