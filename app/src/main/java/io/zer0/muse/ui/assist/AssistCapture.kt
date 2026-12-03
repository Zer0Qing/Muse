package io.zer0.muse.ui.assist

internal class AssistCapture<Image>(
    private val expectText: Boolean,
    private val expectImage: Boolean,
) {
    data class Result<Image>(val snapshot: AssistSnapshot, val image: Image?)

    private var snapshot: AssistSnapshot? = null
    private var image: Image? = null
    private var imageReceived = false
    private var imageAllowed = false
    private var finished = false

    fun acceptText(value: AssistSnapshot, allowImage: Boolean) {
        if (!expectText || finished || snapshot != null) return
        snapshot = value
        imageAllowed = allowImage
        if (!allowImage) image = null
    }

    fun acceptImage(value: Image?) {
        if (!expectImage || !expectText || finished || imageReceived) return
        imageReceived = true
        if (snapshot == null || imageAllowed) image = value
    }

    fun takeResult(timedOut: Boolean = false): Result<Image>? {
        if (finished) return null
        if (!timedOut && expectText && snapshot == null) return null
        if (!timedOut && imageAllowed && expectImage && !imageReceived) return null
        finished = true
        val result = Result(snapshot ?: AssistSnapshot(), image.takeIf { imageAllowed })
        image = null
        return result
    }
}
