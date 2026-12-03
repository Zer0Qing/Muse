package io.zer0.muse.ui.assist

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import io.zer0.common.Logger
import io.zer0.muse.MainActivity

internal fun openAssistPreview(context: Context, captureId: Long, snapshot: AssistSnapshot): Boolean {
    if (!AssistInbox.publish(captureId, snapshot)) return false
    Handler(Looper.getMainLooper()).postDelayed({ AssistInbox.dismissExpiredCapture(captureId) }, AssistInbox.HOLD_MS)
    return runCatching {
        val intent = Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        context.startActivity(intent)
        true
    }.onFailure {
        AssistInbox.dismissCapture(captureId)
        Logger.w("AssistPreview", "无法打开屏幕内容预览：${it.javaClass.simpleName}")
    }.getOrDefault(false)
}
