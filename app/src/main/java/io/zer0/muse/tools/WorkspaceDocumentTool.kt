package io.zer0.muse.tools

import io.zer0.common.AppJson
import io.zer0.common.Hashing
import io.zer0.common.Logger
import io.zer0.common.Result
import io.zer0.common.resultOf
import io.zer0.muse.data.artifact.ArtifactEntity
import io.zer0.muse.data.artifact.ArtifactRepository
import io.zer0.muse.data.artifact.WORKSPACE_FILE_ARTIFACT_TYPE
import io.zer0.muse.data.artifact.WorkspaceDocumentFormat
import io.zer0.muse.data.artifact.WorkspaceDocumentTable
import io.zer0.muse.data.artifact.WorkspaceDocumentWriter
import io.zer0.muse.data.artifact.WorkspaceFileArtifact
import io.zer0.muse.workspace.WorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.Uuid

internal object WorkspaceDocumentTool {
    const val NAME = "workspace_generate_file"
    private const val MAX_INPUT_CHARS = 100_000

    fun toolDef() = ToolRegistry.ToolDef(
        name = NAME,
        description = "创建新文件并附到当前对话，可在产物中心预览或另存。路径后缀支持 .pdf、.docx、.xlsx 和 .svg（条形图）。已有文件不会被覆盖。",
        parameters = mapOf(
            "path" to "工作区相对路径，可带已授权的挂载前缀",
            "title" to "产物标题",
            "content" to "PDF 或 DOCX 的纯文本正文",
            "table" to "XLSX 或条形图的数据对象，含 columns 字符串数组和 rows 二维数组。条形图的第二列是数值。",
        ),
        required = setOf("path"),
        parameterTypes = mapOf("table" to "object"),
        riskLevel = ToolRiskLevel.HIGH,
    )

    suspend fun execute(
        args: Map<String, String>,
        context: ToolExecutionContext?,
        workspace: WorkspaceManager,
        artifacts: ArtifactRepository,
    ): ToolOutcome {
        val execution = context ?: return ToolOutcome.error("需要会话上下文才能保存产物")
        val session = execution.sessionId?.takeIf(String::isNotBlank)
            ?: return ToolOutcome.error("需要会话上下文才能保存产物")
        val stage = execution.stageWorkspaceGeneratedFile
        if (execution.stageWorkspaceArtifact != null && stage == null) {
            return ToolOutcome.error("此步骤使用文本候选审核，请用 workspace_write 先暂存内容")
        }
        val message = execution.messageId?.takeIf(String::isNotBlank)
        if (stage == null && message == null) return ToolOutcome.error("需要消息上下文才能保存产物")
        val path = args["path"]?.trim()?.takeIf(String::isNotEmpty) ?: return ToolOutcome.error("需要文件路径")
        val format = WorkspaceDocumentFormat.fromPath(path)
            ?: return ToolOutcome.error("请选择 .pdf、.docx、.xlsx 或 .svg 后缀")
        execution.resourceScope?.let { scope ->
            val mounts = workspace.mounts().mapTo(mutableSetOf()) { it.id }
            WorkspaceTool.resourceScopeError(NAME, args, scope, mounts)?.let { return ToolOutcome.error(it) }
        }
        val title = args["title"]?.trim()?.take(120)?.takeIf(String::isNotEmpty)
            ?: path.substringAfterLast('/').substringBeforeLast('.').take(120).ifBlank { format.extension.uppercase() }
        val bytes = when (val rendered = resultOf { render(format, title, args, stage != null) }) {
            is Result.Success -> rendered.data
            is Result.Error -> return ToolOutcome.error(
                rendered.throwable?.takeIf { it is IllegalArgumentException }?.message ?: "无法生成该格式的文件",
            )
        }
        return workspace.withFileReferences {
            if (execution.mayExecute?.invoke() == false) return@withFileReferences ToolOutcome.error("当前任务已停止")
            currentCoroutineContext().ensureActive()
            if (stage != null) {
                val step = execution.stepId?.takeIf(String::isNotBlank)
                    ?: return@withFileReferences ToolOutcome.error("需要当前任务步骤才能暂存文件")
                val staged = stage(step, path, title, bytes)
                    ?: return@withFileReferences ToolOutcome.error("无法暂存此文件，请核对目标路径是否可写、文件名是否已存在")
                return@withFileReferences ToolOutcome.ok("文件已暂存，审核通过后保存到工作区。", mapOf("stagedArtifact" to staged, "path" to path))
            }
            when (val saved = workspace.createGeneratedFile(path, bytes, session)) {
                is WorkspaceManager.GeneratedFileResult.Failed -> ToolOutcome.error(saved.reason)
                is WorkspaceManager.GeneratedFileResult.Created -> withContext(NonCancellable) {
                    recordArtifact(saved.path, bytes, format, title, session, requireNotNull(message), artifacts)
                }
            }
        }
    }

    private suspend fun render(format: WorkspaceDocumentFormat, title: String, args: Map<String, String>, staged: Boolean): ByteArray =
        withContext(Dispatchers.Default) {
            val operation = currentCoroutineContext()
            if (staged) requireShareableDocumentText(title)
            when (format) {
                WorkspaceDocumentFormat.PDF -> WorkspaceDocumentWriter.pdf(title, documentText(args, staged)) { operation.ensureActive() }
                WorkspaceDocumentFormat.WORD -> WorkspaceDocumentWriter.docx(title, documentText(args, staged))
                WorkspaceDocumentFormat.SHEET -> WorkspaceDocumentWriter.xlsx(readTable(args, staged))
                WorkspaceDocumentFormat.CHART -> WorkspaceDocumentWriter.chart(title, readTable(args, staged))
            }
        }

    private fun documentText(args: Map<String, String>, staged: Boolean): String =
        requireInput(args, "content").also { if (staged) requireShareableDocumentText(it) }

    private fun requireInput(args: Map<String, String>, key: String): String {
        val input = args[key]?.takeIf(String::isNotBlank) ?: throw IllegalArgumentException("需要参数 $key")
        require(input.length <= MAX_INPUT_CHARS) { "输入过长，请拆分后生成" }
        return input
    }

    private fun readTable(args: Map<String, String>, staged: Boolean): WorkspaceDocumentTable {
        val source = requireInput(args, "table")
        val table = resultOf { AppJson.decodeFromString(WorkspaceDocumentTable.serializer(), source) }
            .getOrNull() ?: throw IllegalArgumentException("table 需要 columns 和 rows，单元格使用文字、数值、布尔值或空值")
        if (staged) {
            requireShareableDocumentText(table.columns.joinToString("\n"))
            requireShareableDocumentText(table.rows.joinToString("\n") { row -> row.joinToString(" ") { it.content } })
            val sensitive = table.columns.indices.filter { ToolDataPrivacy.isSensitiveFieldLabel(table.columns[it]) }
            require(sensitive.none { column ->
                table.rows.any { row -> row.getOrNull(column)?.contentOrNull?.isNotBlank() == true }
            }) {
                "产物含疑似凭据，请移除后再生成"
            }
        }
        return table
    }

    private fun requireShareableDocumentText(text: String) {
        require(ToolDataPrivacy.redactText(text) == text) { "产物含疑似凭据，请移除后再生成" }
    }

    private suspend fun recordArtifact(
        path: String,
        bytes: ByteArray,
        format: WorkspaceDocumentFormat,
        title: String,
        session: String,
        message: String,
        artifacts: ArtifactRepository,
    ): ToolOutcome {
        val id = Uuid.random().toString()
        val file = WorkspaceFileArtifact(
            path, path.substringAfterLast('/'), format.mimeType, bytes.size.toLong(),
            contentSha256 = Hashing.sha256Hex(bytes),
        )
        val saved = resultOf {
            artifacts.upsert(
                ArtifactEntity(
                    id = id,
                    sessionId = session,
                    messageId = message,
                    title = title,
                    type = WORKSPACE_FILE_ARTIFACT_TYPE,
                    content = file.encode(),
                    language = if (format == WorkspaceDocumentFormat.CHART) "chart" else format.extension,
                ),
            )
        }.onError { _, error -> Logger.w("WorkspaceDocumentTool", "文件已写入，产物登记失败: ${error?.javaClass?.simpleName}") }
        if (!saved.isSuccess) return ToolOutcome.error("文件已保存到 $path，产物卡片登记失败", mapOf("path" to path))
        return ToolOutcome.ok("文件已保存到 $path，可从对话产物或产物中心打开。", mapOf("path" to path, "artifactId" to id))
    }
}
