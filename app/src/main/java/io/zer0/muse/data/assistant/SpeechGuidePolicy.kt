package io.zer0.muse.data.assistant

import android.content.Context
import io.zer0.common.Result
import io.zer0.common.resultOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** 全局模型输出风格。 */
enum class SpeechGuideStyle {
    /** 关闭时保留原始请求。 */
    OFF,

    /** 以自然表达为默认风格，保留任务要求的语气和格式。 */
    CONVERSATIONAL,
    ;

    companion object {
        /** 存不认识的值（降级安装、手改文件）回落默认档，不能抛。 */
        fun fromName(raw: String?): SpeechGuideStyle = entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CONVERSATIONAL
    }
}

internal object SpeechGuidePolicy {

    fun instruction(style: SpeechGuideStyle): String = when (style) {
        SpeechGuideStyle.OFF -> ""
        SpeechGuideStyle.CONVERSATIONAL ->
            """
            发言指南
            遵循用户要求、助手人设和任务指定的语言、语气与格式。
            闲聊顺着话题接话，简单问题直接回答。复杂任务先给结论或当前结果，再补必要的理由、步骤和限制。按内容需要使用标题和列表，省掉套话和重复总结。
            只要求 JSON、代码或固定格式时，只输出指定内容。转录、逐字引用和原样输出时，保留原文。
            """.trimIndent()
    }
}

/**
 * 发言指南的落盘：`filesDir/speech_guide_policy.json`。
 *
 * 只做**全局一档**，不按助手覆盖 —— 这是「回复像不像聊天」这种全应用一致的写作习惯，
 * 逐助手配置只会多出一层要维护的覆盖表。要按助手分档时再扩，不动现有键。
 */
@Serializable
private data class SpeechGuideFile(
    val style: String = SpeechGuideStyle.CONVERSATIONAL.name,
    val schema: Int = 0,
)

class SpeechGuideStore private constructor(context: Context) {

    private val file = File(context.applicationContext.filesDir, FILE_NAME)
    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val styleState = MutableStateFlow(readFromDisk())

    /** 当前档位（供界面显示）。坏文件当默认档处理。 */
    val snapshot: StateFlow<SpeechGuideStyle> = styleState.asStateFlow()

    suspend fun style(): SpeechGuideStyle = styleState.value

    suspend fun set(style: SpeechGuideStyle): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            resultOf<Unit> {
                writeToDisk(style)
                styleState.value = style
            }
        }
    }

    private fun readFromDisk(): SpeechGuideStyle {
        if (!file.isFile) return SpeechGuideStyle.CONVERSATIONAL
        return runCatching {
            val decoded = json.decodeFromString(SpeechGuideFile.serializer(), file.readText())
            SpeechGuideStyle.fromName(decoded.style)
        }.getOrElse { error ->
            io.zer0.common.Logger.w("SpeechGuideStore", "读取发言指南设置失败", error)
            SpeechGuideStyle.CONVERSATIONAL
        }
    }

    private fun writeToDisk(style: SpeechGuideStyle) {
        io.zer0.muse.data.AtomicFileStore.writeText(
            file,
            json.encodeToString(SpeechGuideFile.serializer(), SpeechGuideFile(style.name, CURRENT_SCHEMA)),
        )
    }

    companion object {
        const val FILE_NAME = "speech_guide_policy.json"

        /** 当前文件 schema；旧文件无此字段解码为 0。 */
        private const val CURRENT_SCHEMA = 1

        @Volatile
        private var shared: SpeechGuideStore? = null

        fun of(context: Context): SpeechGuideStore {
            shared?.let { return it }
            return synchronized(this) {
                shared ?: SpeechGuideStore(context).also { shared = it }
            }
        }

        /** 仅测试用：隔离单例。 */
        internal fun resetForTests() {
            synchronized(this) { shared = null }
        }
    }
}
