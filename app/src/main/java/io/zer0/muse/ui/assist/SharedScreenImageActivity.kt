package io.zer0.muse.ui.assist

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import io.zer0.common.AppDispatchers
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.intent.hasExternalShareGrant
import io.zer0.muse.intent.sharedStreamUris
import io.zer0.muse.ui.chat.encodeSharedChatImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

internal data class SharedScreenImageRequest(val uri: Uri, val caption: String) {
    companion object {
        fun parse(intent: Intent): SharedScreenImageRequest? {
            if (intent.action != Intent.ACTION_SEND || intent.type?.startsWith("image/", ignoreCase = true) != true) return null
            val uri = intent.sharedStreamUris().singleOrNull() ?: return null
            if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) return null
            val caption = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.take(AssistHandoff.MAX_TEXT_CHARS)?.toString().orEmpty()
            return SharedScreenImageRequest(uri, caption)
        }
    }
}

class SharedScreenImageActivity : ComponentActivity() {
    private var started = false
    private var preparation: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val progress = ProgressBar(this).apply {
            contentDescription = getString(R.string.assist_shared_image_loading)
        }
        setContentView(FrameLayout(this).apply {
            addView(
                progress,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
            )
        })
    }

    override fun onResume() {
        super.onResume()
        if (started) return
        started = true
        val request = runCatching { SharedScreenImageRequest.parse(intent) }
            .onFailure { Logger.w(TAG, "无法解析图片分享：${it.javaClass.simpleName}") }.getOrNull()
        if (request == null) {
            reportUnavailable()
            finish()
            return
        }
        val captureId = AssistInbox.beginCapture()
        preparation = lifecycleScope.launch {
            when (val image = prepare(request.uri)) {
                is Prepared.Image -> {
                    val opened = openAssistPreview(
                        this@SharedScreenImageActivity,
                        captureId,
                        AssistSnapshot(contentText = request.caption, imageBase64 = image.base64, isSharedImage = true),
                    )
                    if (!opened) reportUnavailable()
                }
                Prepared.Failure.TOO_LARGE -> Toast.makeText(
                    this@SharedScreenImageActivity,
                    getString(R.string.assist_shared_image_too_large, MAX_IMAGE_MIB),
                    Toast.LENGTH_LONG,
                ).show()
                Prepared.Failure.UNAVAILABLE -> reportUnavailable()
            }
            finish()
        }
        lifecycleScope.launch {
            delay(PREPARE_TIMEOUT_MS)
            if (preparation?.isActive == true && !isFinishing) {
                preparation?.cancel()
                reportUnavailable()
                finish()
            }
        }
    }

    override fun onStop() {
        preparation?.cancel()
        if (!isFinishing) finish()
        super.onStop()
    }

    private fun reportUnavailable() = Toast.makeText(this, R.string.assist_shared_image_unavailable, Toast.LENGTH_LONG).show()

    private sealed interface Prepared {
        data class Image(val base64: String) : Prepared
        enum class Failure : Prepared { TOO_LARGE, UNAVAILABLE }
    }

    private suspend fun prepare(uri: Uri): Prepared = try {
        runInterruptible(AppDispatchers.io) {
            if (!hasExternalShareGrant(uri)) return@runInterruptible Prepared.Failure.UNAVAILABLE
            val bytes = contentResolver.openInputStream(uri)?.use { readBounded(it) }
                ?: return@runInterruptible Prepared.Failure.UNAVAILABLE
            if (bytes.isEmpty()) return@runInterruptible Prepared.Failure.UNAVAILABLE
            val encoded = encodeSharedChatImage(bytes)
            if (encoded.isBlank()) Prepared.Failure.UNAVAILABLE else Prepared.Image(encoded)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: SharedImageTooLarge) {
        Prepared.Failure.TOO_LARGE
    } catch (error: Exception) {
        Logger.w(TAG, "无法准备分享的图片：${error.javaClass.simpleName}")
        Prepared.Failure.UNAVAILABLE
    }

    private class SharedImageTooLarge : IOException()

    private fun readBounded(input: InputStream): ByteArray = ByteArrayOutputStream().use { output ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var count = input.read(buffer)
        while (count >= 0) {
            if (count > MAX_IMAGE_BYTES - output.size()) throw SharedImageTooLarge()
            output.write(buffer, 0, count)
            count = input.read(buffer)
        }
        output.toByteArray()
    }

    private companion object {
        const val TAG = "SharedScreenImage"
        const val MAX_IMAGE_MIB = 16
        const val MAX_IMAGE_BYTES = MAX_IMAGE_MIB * 1024 * 1024
        const val PREPARE_TIMEOUT_MS = 8_000L
    }
}
