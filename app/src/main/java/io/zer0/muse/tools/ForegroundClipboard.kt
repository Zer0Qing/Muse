package io.zer0.muse.tools

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.annotation.StringRes
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.ui.common.CurrentActivityTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ForegroundClipboard(
    private val context: Context,
    private val hasFocus: () -> Boolean = {
        CurrentActivityTracker.current()?.let { activity ->
            !activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus() &&
                activity.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true
        } == true
    },
) {
    sealed interface Access<out T> {
        data class Success<T>(val value: T) : Access<T>
        data class Error(val reason: Failure) : Access<Nothing>
    }

    enum class Failure(val code: String, @param:StringRes val messageId: Int) {
        NOT_FOREGROUND("clipboard_not_foreground", R.string.tool_clipboard_need_focus),
        UNAVAILABLE("clipboard_unavailable", R.string.tool_clipboard_unavailable),
        NON_TEXT("clipboard_non_text", R.string.tool_clipboard_non_text),
        SENSITIVE("clipboard_sensitive", R.string.tool_clipboard_sensitive),
        TOO_LONG("clipboard_too_long", R.string.tool_clipboard_too_long),
    }

    suspend fun read(): Access<String> = access { clipboard ->
        val clip = clipboard.primaryClip
        if (!hasFocus()) return@access Access.Error(Failure.NOT_FOREGROUND)
        if (clip == null || clip.itemCount == 0) return@access Access.Success("")
        if (clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true) {
            return@access Access.Error(Failure.SENSITIVE)
        }
        // Reading the item directly keeps URI contents and intents out of the model request.
        val text = clip.getItemAt(0).text ?: return@access Access.Error(Failure.NON_TEXT)
        if (text.length > MAX_TEXT_LENGTH) return@access Access.Error(Failure.TOO_LONG)
        Access.Success(text.toString())
    }

    suspend fun write(text: String, label: String, sensitive: Boolean): Access<Int> {
        if (text.length > MAX_TEXT_LENGTH) return Access.Error(Failure.TOO_LONG)
        return access { clipboard ->
            val clip = ClipData.newPlainText(label.take(100), text)
            if (sensitive) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            clipboard.setPrimaryClip(clip)
            Access.Success(text.length)
        }
    }

    private suspend fun <T> access(block: (ClipboardManager) -> Access<T>): Access<T> =
        withContext(Dispatchers.Main.immediate) {
            if (!hasFocus()) return@withContext Access.Error(Failure.NOT_FOREGROUND)
            val result = resultOf {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                    ?: return@resultOf Access.Error(Failure.UNAVAILABLE)
                block(clipboard)
            }.onError { _, cause ->
                Logger.w("ForegroundClipboard", "System clipboard action failed: ${cause?.javaClass?.simpleName}")
            }.getOrNull()
            result ?: Access.Error(if (hasFocus()) Failure.UNAVAILABLE else Failure.NOT_FOREGROUND)
        }

    companion object {
        const val MAX_TEXT_LENGTH = 16_000
    }
}
