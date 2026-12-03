package io.zer0.muse.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Base64
import androidx.annotation.RequiresApi
import io.zer0.ai.ChatService
import io.zer0.ai.core.MessageRole
import io.zer0.ai.core.Model
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.core.UIMessage
import io.zer0.ai.image.ImageService
import io.zer0.common.AppDispatchers
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.data.media.MediaGenerationRoute
import io.zer0.muse.data.media.MediaGenerationRouting
import io.zer0.muse.data.SettingsRepository
import io.zer0.muse.data.session.SessionRepository
import io.zer0.muse.doc.OcrManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.uuid.Uuid

/**
 * v1.135: 视频附件处理回调类型。
 */
private typealias VideoHandler = io.zer0.muse.ui.chat.VideoAttachmentHandler

/**
 * 选出真正能出图的模型。
 *
 * 优先用调用方指定的模型;它不支持图片输出时,退回该供应商第一个支持图片输出的模型。
 * 返回 null 表示这个供应商没有可出图模型 —— 调用方应报错,而不是把一个文本模型
 * 推给图片接口去拿一个看不懂的上游错误。
 *
 * @param provider 本次绘图使用的供应商(可能为 null,此时无从兜底)
 * @param requested 调用方首选模型(设置里的绘图模型或当前选中模型,可能为 null)
 */
internal fun resolveImageCapableModel(provider: ProviderConfig?, requested: Model?): Model? = requested?.takeIf { it.supportsImageOutput() }
    ?: provider?.models?.firstOrNull { it.supportsImageOutput() }

internal suspend fun readImageContentBase64(uri: Uri, context: Context): String =
    withContext(AppDispatchers.io) {
        try {
            val resolver = context.contentResolver
            val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                decodeChatImage(ImageDecoder.createSource(resolver, uri))
            } else {
                decodeLegacyChatImage { resolver.openInputStream(uri) }
            } ?: return@withContext ""

            try {
                encodeChatImage(bitmap)
            } finally {
                bitmap.recycle()
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: IOException) {
            Logger.w("ImageGenCoordinator", "Image could not be read: ${error.javaClass.simpleName}")
            ""
        } catch (error: SecurityException) {
            Logger.w("ImageGenCoordinator", "Image access was denied: ${error.javaClass.simpleName}")
            ""
        } catch (error: IllegalArgumentException) {
            Logger.w("ImageGenCoordinator", "Image was not accepted by the decoder: ${error.javaClass.simpleName}")
            ""
        }
    }

private const val IMAGE_INPUT_SCALE_TARGET = 1024
private const val IMAGE_INPUT_JPEG_QUALITY = 85
private const val MAX_ENCODED_IMAGE_LENGTH = 2 * 1024 * 1024

private fun chatImageSample(width: Int, height: Int): Int {
    var sample = 1
    while (maxOf(width, height) / sample > IMAGE_INPUT_SCALE_TARGET) sample *= 2
    return sample
}

@RequiresApi(Build.VERSION_CODES.P)
private fun decodeChatImage(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
    decoder.setTargetSampleSize(chatImageSample(info.size.width, info.size.height))
}

private fun decodeLegacyChatImage(open: () -> InputStream?): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val options = BitmapFactory.Options().apply { inSampleSize = chatImageSample(bounds.outWidth, bounds.outHeight) }
    return open()?.use { BitmapFactory.decodeStream(it, null, options) }
}

internal fun encodeSharedChatImage(bytes: ByteArray): String {
    val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        decodeChatImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
    } else {
        decodeLegacyChatImage { ByteArrayInputStream(bytes) }
    } ?: return ""
    return try {
        encodeChatImage(bitmap)
    } finally {
        bitmap.recycle()
    }
}

internal fun encodeChatImage(bitmap: Bitmap): String {
    val edge = maxOf(bitmap.width, bitmap.height)
    val scaled = if (edge > IMAGE_INPUT_SCALE_TARGET) {
        val scale = IMAGE_INPUT_SCALE_TARGET.toDouble() / edge
        Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true)
    } else {
        bitmap
    }
    return try {
        val readable = if (scaled.config == Bitmap.Config.HARDWARE) {
            scaled.copy(Bitmap.Config.ARGB_8888, false) ?: return ""
        } else {
            scaled
        }
        try {
            ByteArrayOutputStream().use { output ->
                if (!readable.compress(Bitmap.CompressFormat.JPEG, IMAGE_INPUT_JPEG_QUALITY, output)) return ""
                Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                    .takeIf { it.length <= MAX_ENCODED_IMAGE_LENGTH }.orEmpty()
            }
        } finally {
            if (readable !== scaled) readable.recycle()
        }
    } finally {
        if (scaled !== bitmap) scaled.recycle()
    }
}

/**
 * v1.105 阶段 1: 从 ChatViewModel 抽离的图片相关 Coordinator。
 *
 * 职责:
 *  - pickVisualAttachments: 读取用户选中的视觉附件或识别文字
 *  - removePendingImage: 移除待发送图片
 *  - generateImage: 绘图入口(按 Provider 分支)
 *  - generateImageViaOpenAi / generateImageViaGemini: 各 Provider 绘图实现
 *
 * 不持有 state,通过 [accessor] 读写 ChatViewModel 的 state;
 * 持有 [imageJob] 控制单次绘图任务(可被取消)。
 *
 * 公开方法签名与原 ChatViewModel 完全一致,UI 层零改动。
 */
class ImageGenCoordinator(
    private val accessor: ChatStateAccessor,
    private val imageService: ImageService,
    private val settings: SettingsRepository,
    private val sessionRepository: SessionRepository,
    private val ocrManager: OcrManager,
    @Suppress("UNUSED_PARAMETER") private val chatService: ChatService,
    private val appContext: Context,
    private val mediaGenerationManager: io.zer0.muse.data.media.MediaGenerationManager? = null,
) {

    private val tag = "ChatVM"

    /** 当前图片生成任务(可被新任务取消)。 */
    private var imageJob: Job? = null

    /** 多选相册图片会并发读取,用锁保证 pendingImages 追加不会互相覆盖。 */
    private val pendingImageMutex = Mutex()

    /**
     * F-09: 当前媒体任务 id(每次生成分配独立 UUID)。
     * 旧任务被取消后其 finally 不得覆盖新任务状态(isGeneratingImage 竞态守卫)。
     */
    private var currentMediaTaskId: String? = null

    companion object {
        /**
         * 单次待发送图片上限。
         *
         * 旧值是硬编码的 4（写在判断里），一次只能选四张，想多发得反复打开相册。
         * 提到 10 的原因：
         *  - 内存：单张压缩到长边 1024px / JPEG 85，约 200-400KB（base64 后），
         *    10 张约 2-4MB，在可接受范围；
         *  - 上游：多数视觉模型单次支持 10-20 张，取 10 能覆盖主流模型，
         *    再高会撞到部分模型的单请求上限，用户看到的是发送失败而不是“选多了”。
         *
         * 相册选择器的多选上限与本值保持一致，避免“选得到但发不了”。
         */
        const val MAX_PENDING_IMAGES = 10
    }

    internal fun pickVisualAttachments(
        uris: List<Uri>,
        context: Context,
        asOcr: Boolean,
        recipientStillCurrent: () -> Boolean,
        reportError: (String) -> Unit,
    ) {
        accessor.coroutineScope.launch {
            pendingImageMutex.withLock {
                if (!recipientStillCurrent()) return@withLock
                if (asOcr) accessor.update { it.copy(isOcrProcessing = true) }
                try {
                    for (uri in uris) {
                        if (!recipientStillCurrent()) break
                        if (!asOcr && accessor.snapshot.pendingImages.size >= MAX_PENDING_IMAGES) {
                            reportError(context.getString(R.string.agent_screen_attachment_limit, MAX_PENDING_IMAGES))
                            break
                        }
                        try {
                            if (asOcr) {
                                val text = ocrManager.recognize(uri, context)
                                if (!recipientStillCurrent()) break
                                if (text.isBlank()) reportError(context.getString(R.string.err_image_gen_ocr_failed))
                                else accessor.appendInputAtomically(text)
                                continue
                            }
                            val isVideo = withContext(AppDispatchers.io) {
                                context.contentResolver.getType(uri)?.startsWith("video/") == true
                            }
                            if (!recipientStillCurrent()) break
                            val attachments = if (isVideo) {
                                VideoHandler().extractKeyFrames(uri, context, frameCount = 3)
                            } else {
                                listOf(readImageContentBase64(uri, context)).filter(String::isNotEmpty)
                            }
                            if (!recipientStillCurrent()) break
                            when {
                                attachments.isEmpty() -> reportError(
                                    context.getString(if (isVideo) R.string.err_image_gen_video_no_frames else R.string.err_image_gen_read_failed),
                                )
                                accessor.snapshot.pendingImages.size + attachments.size > MAX_PENDING_IMAGES -> {
                                    reportError(context.getString(R.string.agent_screen_attachment_limit, MAX_PENDING_IMAGES))
                                }
                                else -> accessor.update { state ->
                                    if (recipientStillCurrent()) state.copy(pendingImages = state.pendingImages + attachments)
                                    else state
                                }
                            }
                        } catch (error: kotlinx.coroutines.CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Logger.w(tag, "Could not import a visual attachment: ${error.javaClass.simpleName}")
                            if (recipientStillCurrent()) reportError(context.getString(R.string.err_image_gen_read_failed))
                        }
                    }
                } finally {
                    if (asOcr) accessor.update { it.copy(isOcrProcessing = false) }
                }
            }
        }
    }

    fun removePendingImage(index: Int) {
        accessor.update { state ->
            if (index !in state.pendingImages.indices) state
            else state.copy(pendingImages = state.pendingImages.toMutableList().also { it.removeAt(index) })
        }
    }

    /** Cancel any active Draw Mode image generation job and clear loading flag. */
    fun cancelImageGeneration() {
        imageJob?.cancel()
        imageJob = null
        currentMediaTaskId = null
        accessor.update { it.copy(isGeneratingImage = false) }
    }

    /**
     * P5-G + Phase 10.2: 生成图片。
     *
     * 按 Provider 类型分支:
     *  - OpenAI 兼容: 走 ImageService(独立 /images/generations 端点,返回 URL)
     *  - Gemini:      走 streamChat 多模态路径(responseModalities 含 image,收集 ImageDelta base64)
     *  - Anthropic:   不支持
     *
     * [updateAssistant] 由 ChatViewModel 提供(因为该方法内部调用了 extractThinkContent 等流式相关逻辑,
     * 与流式 Coordinator 强耦合,留在 ViewModel 中转调)。
     */
    fun generateImage(
        prompt: String,
        sessionId: String,
        addError: (ChatErrorType, String) -> Unit,
        @Suppress("UNUSED_PARAMETER")
        updateAssistant: (
            id: Uuid,
            content: String,
            reasoning: String?,
            imageBase64List: List<String>?,
            imageUrls: List<String>?,
            isStreaming: Boolean,
        ) -> Unit,
    ) {
        val userMsg = UIMessage(role = MessageRole.USER, content = "[绘图] $prompt")
        val assistantMsg = UIMessage(role = MessageRole.ASSISTANT, content = "")
        accessor.updateMessages { it + userMsg + assistantMsg }
        accessor.update {
            it.copy(
                input = "",
                isGeneratingImage = true,
                errors = emptyList(),
            )
        }
        accessor.coroutineScope.launch {
            sessionRepository.appendMessage(sessionId, userMsg)
        }
        imageJob?.cancel()
        // F-09: 独立媒体任务 id 管理生成生命周期 — 消息只引用结果,
        // 状态更新(isGeneratingImage)以当前任务为准, 旧任务 finally 不得覆盖新任务
        val mediaTaskId = kotlin.uuid.Uuid.random().toString()
        currentMediaTaskId = mediaTaskId
        Logger.i(tag, "绘图任务开始 mediaTask=$mediaTaskId | prompt=${prompt.take(60)}")
        imageJob = accessor.coroutineScope.launch(AppDispatchers.io) {
            try {
                val imageGenConfig = settings.imageGenConfigFlow.first()
                val currentProvider = settings.get()
                val preferredImageModel = if (imageGenConfig.providerId.isBlank() && imageGenConfig.modelId.isBlank()) {
                    resolveImageCapableModel(currentProvider, settings.getSelectedModel())?.id.orEmpty()
                } else {
                    imageGenConfig.modelId
                }
                when (val route = MediaGenerationRouting.resolveImage(
                    providers = settings.providersFlow.first(),
                    activeProviderId = currentProvider?.id,
                    providerId = imageGenConfig.providerId,
                    modelId = preferredImageModel,
                )) {
                    is MediaGenerationRoute.Ready ->
                        generateImageViaService(prompt, sessionId, assistantMsg.id, route.provider, route.modelId, addError)
                    is MediaGenerationRoute.Unavailable -> if (currentMediaTaskId == mediaTaskId) {
                        addError(ChatErrorType.UNKNOWN, appContext.getString(route.issue.messageRes))
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Exception) {
                Logger.e(tag, "image gen failed mediaTask=$mediaTaskId", t)
                if (currentMediaTaskId == mediaTaskId) {
                    accessor.update {
                        it.copy(
                            errors =
                            listOf(
                                ChatError(
                                    type = ChatErrorType.UNKNOWN,
                                    message =
                                    appContext.getString(
                                        R.string.err_image_gen_failed,
                                        t.message
                                            ?: appContext.getString(R.string.err_chat_unknown),
                                    ),
                                ),
                            ),
                            isGeneratingImage = false,
                        )
                    }
                }
            } finally {
                // 9.1 修复: 任何路径下都重置 isGeneratingImage,避免错误路径早返回时 loading 卡死
                // F-09: 仅当前任务可重置 — 旧任务 finally 不得覆盖新任务的 isGeneratingImage
                if (currentMediaTaskId == mediaTaskId) {
                    accessor.update { it.copy(isGeneratingImage = false) }
                }
            }
        }
    }

    /** Unified image generation path via ImageService + local Media Studio persistence. */
    private suspend fun generateImageViaService(
        prompt: String,
        sessionId: String,
        assistantId: Uuid,
        providerConfig: ProviderConfig,
        modelId: String,
        addError: (ChatErrorType, String) -> Unit,
    ) {
        val effectiveModel = modelId.ifBlank { imageService.defaultModelFor(providerConfig).orEmpty() }
        val rawUrls = imageService.generate(
            prompt,
            accessor.snapshot.imageGenParams.copy(model = effectiveModel),
            providerConfig,
        )
        if (rawUrls.isEmpty()) {
            accessor.update {
                it.copy(
                    errors = listOf(
                        ChatError(type = ChatErrorType.UNKNOWN, message = appContext.getString(R.string.err_image_gen_no_result)),
                    ),
                    isGeneratingImage = false,
                )
            }
            return
        }
        val urls = mediaGenerationManager?.recordExternalImageResult(
            prompt = prompt,
            providerId = providerConfig.id,
            modelId = effectiveModel,
            rawSources = rawUrls,
            source = io.zer0.muse.data.media.MediaGenTaskEntity.SOURCE_CHAT,
        )?.takeIf { it.isNotEmpty() } ?: rawUrls
        val md = urls.joinToString("\n\n") { "![]($it)" }
        accessor.updateMessages { messages ->
            messages.map { msg ->
                if (msg.id == assistantId) {
                    msg.copy(content = md, imageUrls = urls)
                } else {
                    msg
                }
            }
        }
        accessor.update {
            it.copy(
                isGeneratingImage = false,
                imageGenParams = it.imageGenParams.copy(referenceImageUri = null),
            )
        }
        val finalAssistant = accessor.messagesSnapshot.firstOrNull { it.id == assistantId }
        if (finalAssistant != null) {
            try {
                sessionRepository.upsertMessage(sessionId, finalAssistant)
            } catch (e: Exception) {
                Logger.e(tag, "generateImageViaService upsertMessage failed", e)
                addError(
                    ChatErrorType.UNKNOWN,
                    appContext.getString(R.string.err_image_gen_save_failed, e.message ?: appContext.getString(R.string.err_chat_unknown)),
                )
            }
        }
    }
}
