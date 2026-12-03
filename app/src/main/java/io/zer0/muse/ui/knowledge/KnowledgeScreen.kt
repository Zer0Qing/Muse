@file:Suppress("FunctionNaming", "LongParameterList", "LongMethod", "CyclomaticComplexMethod", "TooManyFunctions", "ThrowsCount")

package io.zer0.muse.ui.knowledge

import io.zer0.muse.tools.CoverImageProviderUnavailableException
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.zer0.common.Logger
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.data.knowledge.KnowledgeDocDao
import io.zer0.muse.data.knowledge.KnowledgeDocEntity
import io.zer0.muse.rag.KnowledgeFolderBrowser
import io.zer0.muse.rag.RagService
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.feedback.MuseToast
import io.zer0.muse.ui.common.form.MuseCapsuleButton
import io.zer0.muse.ui.common.form.MuseFloatingButton
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.museAnimateItem
import io.zer0.muse.ui.common.navigation.MuseTopBar
import io.zer0.muse.ui.common.settings.ConfirmDeleteDialog
import io.zer0.muse.ui.common.state.MuseEmptyState
import io.zer0.muse.ui.common.state.MuseErrorStateBox
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.settings.SettingField
import io.zer0.muse.ui.theme.MuseAnimation
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MuseMotion
import io.zer0.muse.ui.theme.MusePaddings
import io.zer0.muse.ui.theme.MuseShapes
import io.zer0.muse.ui.theme.MuseSpacing
import io.zer0.muse.ui.theme.semiLarge
import io.zer0.muse.util.launchSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.compose.koinInject
import java.security.MessageDigest
import java.util.Locale

// L-KUI1: 内容截断上限,防止超大文档导致 OOM
private const val MAX_CONTENT_LENGTH = 500_000

/** 解析覆盖度写入 metadata_json 的键(不新增 Room 列)。 */
private const val META_COVERAGE = "coverage"
private const val META_COVERAGE_NOTE = "coverageNote"

/**
 * 把解析覆盖度写进 metadata_json(与 folderPath 共存,不覆盖其它键)。
 */
internal fun withParseCoverage(metadataJson: String, coverage: io.zer0.muse.knowledge.ingest.ParseCoverage, coverageNote: String): String {
    val existing = runCatching {
        io.zer0.common.AppJson.parseToJsonElement(metadataJson).jsonObject
    }.getOrDefault(JsonObject(emptyMap()))
    val updated = JsonObject(
        existing + mapOf(
            META_COVERAGE to JsonPrimitive(coverage.name),
            META_COVERAGE_NOTE to JsonPrimitive(coverageNote.trim()),
        ),
    )
    return io.zer0.common.AppJson.encodeToString(JsonObject.serializer(), updated)
}

/** 读出文档的解析覆盖度;未写入过的旧文档返回 null(按完整处理,不改变旧行为)。 */
internal fun parseCoverageOf(metadataJson: String): io.zer0.muse.knowledge.ingest.ParseCoverage? = runCatching {
    io.zer0.common.AppJson.parseToJsonElement(metadataJson)
        .jsonObject[META_COVERAGE]
        ?.jsonPrimitive
        ?.content
}.getOrNull()?.let { name ->
    io.zer0.muse.knowledge.ingest.ParseCoverage.entries.firstOrNull { it.name == name }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KnowledgeScreen(
    onBack: () -> Unit,
    dao: KnowledgeDocDao = koinInject(),
    ragService: io.zer0.muse.rag.RagService = koinInject(),
    documentParser: io.zer0.muse.doc.DocumentParser = koinInject(),
    ocrManager: io.zer0.muse.doc.OcrManager = koinInject(),
    settings: io.zer0.muse.data.SettingsRepository = koinInject(),
    // F-31: 知识库 DAO,用于列出"目标知识库"供导入选择
    kbDao: io.zer0.muse.data.knowledge.KnowledgeBaseDao = koinInject(),
    // v2.4.6: 文件夹 DAO — 让空文件夹可独立存在,并作为检索隔离单位
    folderDao: io.zer0.muse.data.knowledge.KnowledgeFolderDao = koinInject(),
    // v1.0.53: 封面库路由回调(文档详情 → 封面管理页)
    onOpenCoverManager: () -> Unit = {},
    // 知识库级联写操作(删库/目录重命名/目录删除)的唯一实现 —— 与知识库工具共用
    chunkDao: io.zer0.muse.data.knowledge.KnowledgeChunkDao = koinInject(),
    assistantRepository: io.zer0.muse.data.assistant.AssistantRepository = koinInject(),
    database: io.zer0.muse.data.session.MuseDb = koinInject(),
    appScope: kotlinx.coroutines.CoroutineScope = koinInject(),
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var activeDeleteKeys by remember { mutableStateOf(emptySet<String>()) }
    // R3: 解析合同适配器 —— 解析型导入必须走 ParseOutcome,不能只看文本是否为空
    val documentParserAdapter = remember(documentParser) {
        io.zer0.muse.knowledge.ingest.DocumentParserAdapter(documentParser)
    }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    // v1.0.74 fix (前端审计 6.5): 搜索 300ms 防抖 — 原 remember(searchQuery) 每敲一个字符
    // 都重启 Room Flow 查询,输入卡顿。用 snapshotFlow+debounce 驱动实际查询词。
    var debouncedQuery by remember { mutableStateOf("") }
    LaunchedEffect(searchQuery) {
        snapshotFlow { searchQuery }
            .debounce(300)
            .collect { debouncedQuery = it }
    }
    // v1.66: 知识库排序切换(原仅按 updated_at DESC,现支持 4 种排序)
    var sortMode by remember { mutableStateOf(KnowledgeSortMode.UPDATED) }
    // v1.0.62: 下拉刷新键,自增会重建 DAO flow 触发重新查询
    var refreshKey by remember { mutableStateOf(0) }
    var isRefreshing by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    // v1.48: h13 首次加载用 null 显示加载态;搜索场景保留 emptyList,避免每次输入闪加载态
    // M-KB1: 搜索时转义 LIKE 通配符(% _ \),配合 DAO 的 ESCAPE '\' 子句
    // 用 observeAllUser() 在 DB 层排除 is_internal=true 的内部开发文档,避免向用户暴露
    // v1.0.74 fix (前端审计 6.5): 用防抖后的 debouncedQuery 驱动查询
    // ST-01: DAO Flow 加错误捕获 + 重试。loadError 独立于 produceState,
    // producer 仅在 retryKey 变化时重启,避免在 producer 内写 loadError 触发重组死循环。
    var docsRetryKey by remember { mutableStateOf(0) }
    var docsLoadError by remember { mutableStateOf<String?>(null) }
    val docs by produceState<List<KnowledgeDocEntity>?>(
        if (debouncedQuery.isBlank()) null else emptyList(),
        debouncedQuery,
        refreshKey,
        docsRetryKey,
    ) {
        value = if (debouncedQuery.isBlank()) null else emptyList()
        try {
            if (debouncedQuery.isBlank()) {
                dao.observeAllUser().collect { value = it }
            } else {
                dao.search(
                    io.zer0.muse.data.knowledge.KnowledgeDocDao.escapeLikeQuery(debouncedQuery),
                ).collect { value = it }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            docsLoadError = e.message ?: context.getString(R.string.common_load_failed)
        }
    }
    // v1.0.62: 下拉刷新时短暂显示指示器,让重新查询有可感知反馈
    LaunchedEffect(refreshKey) {
        if (refreshKey > 0) {
            isRefreshing = true
            delay(500)
            isRefreshing = false
        }
    }
    var detailTarget by remember { mutableStateOf<KnowledgeDocEntity?>(null) }
    // F-32: 文档重命名 / 正文编辑目标
    var renameTarget by remember { mutableStateOf<KnowledgeDocEntity?>(null) }
    var editContentTarget by remember { mutableStateOf<KnowledgeDocEntity?>(null) }
    var importing by remember { mutableStateOf(false) }
    var importProgress by remember { mutableStateOf("") }
    // v1.67-B: 导入可取消 — 保存 Job 引用,取消时清理半成品文档
    var importJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // v1.67-A: 重新索引状态
    var reindexing by remember { mutableStateOf(false) }
    var reindexDialogVisible by remember { mutableStateOf(false) }
    var reindexProgress by remember { mutableStateOf("") }
    var reindexTarget by remember { mutableStateOf<KnowledgeDocEntity?>(null) }
    // v1.0.53: AI 封面生成状态
    var generatingCover by remember { mutableStateOf(false) }
    val coverGenerator: io.zer0.muse.tools.CoverGenerator = koinInject()
    // v1.0.47 P7-3: 文件过大友好提示
    var fileSizeWarning by remember { mutableStateOf<Pair<String, String>?>(null) }

    // F-31: 导入目标知识库(空串 = 默认知识库)。先选目标 KB,再选文件。
    var importTargetKbId by rememberSaveable { mutableStateOf("") }
    var importTargetFolderPath by rememberSaveable { mutableStateOf("") }
    var browsingKbId by rememberSaveable { mutableStateOf<String?>(null) }
    var currentFolderPath by rememberSaveable { mutableStateOf("") }
    var moveFolderTarget by remember { mutableStateOf<KnowledgeDocEntity?>(null) }
    var showImportTargetDialog by rememberSaveable { mutableStateOf(false) }
    // 选完文件、还没决定导入到哪个库的那一批（普通文件才需要走这一步；压缩包直接开始）
    var pendingImportUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val kbs by kbDao.observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    // v2.4.6: 显式文件夹(含空文件夹)。当前浏览的 KB 下的文件夹记录。
    val explicitFolders by produceState<List<io.zer0.muse.data.knowledge.KnowledgeFolderEntity>>(
        emptyList(),
        browsingKbId,
    ) {
        val kb = browsingKbId
        if (kb == null) {
            value = emptyList()
        } else {
            folderDao.observeByKb(kb).collect { value = it }
        }
    }

    // v2.4.6: 知识库生命周期(KB 新建/重命名/删除/重索引) — 从管理页合并进来
    var creatingKb by remember { mutableStateOf(false) }
    var editingKb by remember { mutableStateOf<io.zer0.muse.data.knowledge.KnowledgeBaseEntity?>(null) }
    var deletingKb by remember { mutableStateOf<io.zer0.muse.data.knowledge.KnowledgeBaseEntity?>(null) }
    var reindexConfirmKb by remember { mutableStateOf<io.zer0.muse.data.knowledge.KnowledgeBaseEntity?>(null) }
    var kbReindexDialogVisible by remember { mutableStateOf(false) }
    var kbReindexProgressPair by remember { mutableStateOf(0 to 0) }
    // v2.4.6: 文件夹生命周期(新建/重命名/删除)
    var creatingFolder by remember { mutableStateOf(false) }
    var renamingFolder by remember { mutableStateOf<String?>(null) }
    var deletingFolder by remember { mutableStateOf<String?>(null) }

    // 知识库级联写操作的共享实现:UI 与 knowledge_delete_kb 工具必须走同一套语义,
    // 否则助手的知识库/文件夹绑定会在删库后变成失效引用。
    val cascade = remember(dao, chunkDao, kbDao, folderDao, ragService, assistantRepository, database) {
        io.zer0.muse.tools.KnowledgeCascade(
            docDao = dao,
            chunkDao = chunkDao,
            kbDao = kbDao,
            folderDao = folderDao,
            ragService = ragService,
            assistantRepository = assistantRepository,
            db = database,
        )
    }

    // F-33: embedding 模型切换检测 — 当前配置 key 与"最近一次索引所用 key"不一致时提示重新索引
    val currentRagConfig by settings.ragConfigFlow.collectAsStateWithLifecycle(initialValue = io.zer0.muse.rag.RagConfig())
    val lastEmbedKey by settings.lastEmbeddingModelKeyFlow.collectAsStateWithLifecycle(initialValue = null)
    val embeddingMigrated = remember(lastEmbedKey, currentRagConfig) {
        lastEmbedKey != null && lastEmbedKey != io.zer0.muse.rag.RagConfig.embeddingModelKey(currentRagConfig)
    }

    // v1.54: 支持导入 txt/md/pdf/docx/epub/图片(OCR),导入后自动分块+生成 embedding 向量索引
    // 单文件导入提取为局部 suspend 函数:返回 true = 该文件导入成功,false = 提前退出(没导成)。
    // 全局 UI 状态(importing / importProgress / importJob)的收尾统一由调用方管理。
    //
    // ReturnCount 抑制的理由:这里是逐文件导入的多条失败路径（文件超限、解析失败、内容为空、
    // 分块数为 0、落库后查不到……），每一条都对应一种要告知用户的真实原因。
    // 拆成十几个小函数会把「一次导入」的流程切碎到无法阅读，反而更容易漏掉半成品清理。
    /**
     * 删除导入中途建出的文档与分块。
     *
     * 分两步:先走 RagService.deleteDocument(清 HNSW/FTS/分块/文档行),
     * 失败再用 DAO 兜底删行 —— 宁可多删一次,也不能把 0 chunk 的空壳留在库里。
     */
    suspend fun cleanupFailedImport(docId: String) {
        resultOf { ragService.deleteDocument(docId) }.onError { msg, t ->
            Logger.w("KnowledgeScreen", "导入失败后清理文档失败: $docId: $msg", t)
            resultOf { chunkDao.deleteByDoc(docId) }
            resultOf { dao.delete(docId) }
        }
    }

    @Suppress("ReturnCount")
    suspend fun importOneDocument(uri: Uri, targetKbId: String, targetFolderPath: String?): Boolean {
        val folderPath = targetFolderPath.orEmpty()
        importProgress = context.getString(R.string.knowledge_reading_file)
        val now = System.currentTimeMillis()
        var createdDocId: String? = null
        return try {
            // L-KUI2: 用 ContentResolver 获取 DISPLAY_NAME,比 lastPathSegment 更可靠
            val fileName = withContext(Dispatchers.IO) {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
                } ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast('%')
            } ?: "doc-$now"
            val lowerName = fileName.lowercase()
            val archiveFormat = ArchiveFormat.fromFileName(lowerName)
            if (archiveFormat != null) {
                importArchiveBundle(
                    archiveUri = uri,
                    archiveName = fileName,
                    format = archiveFormat,
                    deps = ArchiveImportDeps(
                        context = context,
                        kbDao = kbDao,
                        docDao = dao,
                        ragService = ragService,
                        settings = settings,
                        documentParser = documentParser,
                        onProgress = { importProgress = it },
                    ),
                )
                return true
            }
            // v1.0.47 P7-3: 解析型文档/图片仍限制 50MB；纯文本走流式索引。
            val maxFileSizeBytes = 50L * 1024 * 1024
            val fileSize = withContext(Dispatchers.IO) {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (idx >= 0 && cursor.moveToFirst()) cursor.getLong(idx) else -1L
                } ?: -1L
            }
            val isParsedDoc = lowerName.endsWith(".pdf") || lowerName.endsWith(".docx") ||
                lowerName.endsWith(".epub") || lowerName.endsWith(".pptx") ||
                lowerName.endsWith(".xlsx")
            // 旧版 Word(.doc)是 OLE 二进制:既不能当文本读,本地解析链也读不了。
            // 必须在任何读写之前拒收,否则会走「文本候选」分支写出乱码文档+乱码索引。
            val isLegacyDoc = lowerName.endsWith(".doc")
            if (isLegacyDoc) {
                MuseToast.show(context.getString(R.string.knowledge_import_legacy_doc))
                return false
            }
            val isImage = lowerName.endsWith(".png") || lowerName.endsWith(".jpg") ||
                lowerName.endsWith(".jpeg") || lowerName.endsWith(".bmp") ||
                lowerName.endsWith(".webp") || lowerName.endsWith(".gif")
            val isTextCandidate = !isParsedDoc && !isImage
            val unsupportedTextCandidate =
                isTextCandidate &&
                    (KnowledgeArchivePolicy.isArchiveFile(lowerName) || looksBinary(uri, context))
            if (fileSize > maxFileSizeBytes && (!isTextCandidate || unsupportedTextCandidate)) {
                fileSizeWarning = formatFileSize(fileSize) to formatFileSize(maxFileSizeBytes)
                return false
            }
            val parserConfig = try {
                settings.getRagConfig()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                Logger.w("KnowledgeScreen", "读取 RAG 配置失败: ${e.message}")
                io.zer0.muse.rag.RagConfig()
            }
            if (isTextCandidate && !unsupportedTextCandidate) {
                val docId = "doc-$now"
                createdDocId = docId
                val fileType = when {
                    lowerName.endsWith(".md") || lowerName.endsWith(".markdown") -> "md"
                    lowerName.endsWith(".csv") -> "csv"
                    lowerName.endsWith(".json") -> "json"
                    else -> "txt"
                }
                val preview = StringBuilder()
                val digest = MessageDigest.getInstance("SHA-256")
                val textFlow = flow {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw java.io.IOException(context.getString(R.string.knowledge_import_failed_read))
                    input.use { stream ->
                        stream.bufferedReader().use { reader ->
                            val buffer = CharArray(64 * 1024)
                            var totalChars = 0L
                            while (true) {
                                val count = reader.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                totalChars += count
                                if (totalChars > maxFileSizeBytes) {
                                    error(
                                        context.getString(
                                            R.string.code_gap_skill_file_too_large,
                                            maxFileSizeBytes / 1024 / 1024,
                                        ),
                                    )
                                }
                                if (preview.length < MAX_CONTENT_LENGTH) {
                                    preview.append(
                                        buffer,
                                        0,
                                        minOf(count, MAX_CONTENT_LENGTH - preview.length),
                                    )
                                }
                                val piece = String(buffer, 0, count)
                                digest.update(piece.toByteArray(Charsets.UTF_8))
                                emit(piece)
                            }
                        }
                    }
                }.flowOn(Dispatchers.IO)
                dao.upsert(
                    KnowledgeFolderBrowser.withFolderPath(
                        KnowledgeDocEntity(
                            id = docId,
                            title = fileName,
                            content = "",
                            filePath = uri.toString(),
                            fileType = fileType,
                            createdAt = now,
                            updatedAt = now,
                            kbId = targetKbId,
                        ),
                        folderPath,
                    ),
                )
                importProgress = context.getString(R.string.knowledge_chunking)
                val chunkCount = ragService.indexDocumentStreamed(
                    docId = docId,
                    textPieces = textFlow,
                    ragConfig = parserConfig,
                    onProgress = { indexed ->
                        importProgress = context.getString(R.string.knowledge_import_indexed_chunks, indexed)
                    },
                )
                if (chunkCount <= 0) {
                    cleanupFailedImport(docId)
                    createdDocId = null
                    MuseToast.show(context.getString(R.string.knowledge_import_empty))
                    return false
                }
                dao.upsert(
                    (dao.getById(docId) ?: error("document vanished after import: $docId")).copy(
                        content = preview.toString(),
                        chunkCount = chunkCount,
                        embeddingModel = io.zer0.muse.rag.RagConfig.embeddingModelKey(parserConfig),
                        contentHash = digest.digest().joinToString("") { byte -> "%02x".format(byte) },
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                scope.launch { settings.saveLastEmbeddingModelKey(io.zer0.muse.rag.RagConfig.embeddingModelKey(parserConfig)) }
                browsingKbId = targetKbId
                currentFolderPath = folderPath
                MuseToast.show(context.getString(R.string.knowledge_imported_indexed, fileName, chunkCount))
                return true
            }
            // 根据扩展名选择解析方式。解析型文档必须走 ParseOutcome:
            // 「文本非空」不等于「解析完整」—— 扫描件/超页截断都是非空文本。
            var parsedCoverage: io.zer0.muse.knowledge.ingest.ParseCoverage =
                io.zer0.muse.knowledge.ingest.ParseCoverage.COMPLETE
            var parsedCoverageNote = ""
            var parsedBlocks: List<io.zer0.muse.knowledge.ingest.ParsedBlock>? = null
            val content = when {
                isParsedDoc -> {
                    importProgress = context.getString(R.string.knowledge_parsing_doc)
                    val outcome = withContext(Dispatchers.IO) {
                        documentParserAdapter.parseToOutcome(
                            uri = uri,
                            context = context,
                            fileName = fileName,
                            parserType = parserConfig.documentParserType,
                            cloudEndpoint = parserConfig.cloudParserEndpoint,
                            mineruEndpoint = parserConfig.mineruEndpoint,
                            mineruToken = parserConfig.mineruToken,
                        )
                    }
                    when (outcome.coverage) {
                        io.zer0.muse.knowledge.ingest.ParseCoverage.FAILED -> {
                            // 错误串只用于提示,绝不进 chunk 内容
                            MuseToast.show(
                                outcome.error.takeIf { it.isNotBlank() }
                                    ?: context.getString(R.string.knowledge_import_failed_read),
                            )
                            return false
                        }
                        io.zer0.muse.knowledge.ingest.ParseCoverage.NO_TEXT -> {
                            // 不建 chunk、不落库:只留一个 0 块的空壳文档等于告诉用户「导入成功」
                            MuseToast.show(context.getString(R.string.knowledge_import_no_text))
                            return false
                        }
                        io.zer0.muse.knowledge.ingest.ParseCoverage.PARTIAL,
                        io.zer0.muse.knowledge.ingest.ParseCoverage.COMPLETE,
                        -> {
                            parsedCoverage = outcome.coverage
                            parsedCoverageNote = outcome.coverageNote
                            parsedBlocks = outcome.blocks
                            // 用 blocks 文本建索引:截断标记已在适配层从 blocks 里剥离
                            KnowledgeParsedArtifact.joinedText(outcome.blocks).trim()
                        }
                    }
                }
                isImage -> {
                    importProgress = context.getString(R.string.knowledge_ocr)
                    ocrManager.recognize(uri, context)
                }
                else -> {
                    // 其余不应再走文本读取：压缩包/二进制已经在上方被拒绝。
                    // v2.3.1: 压缩包/二进制守卫 — 与管理页(F-31)统一口径。此前主页面无守卫,
                    // 二进制会被当文本读入 → 乱码写库并建立向量索引(静默污染检索,2026-09 反馈)
                    MuseToast.show(context.getString(R.string.knowledge_import_unsupported))
                    return false
                }
            }
            if (content.isNullOrBlank()) {
                // 图片/OCR 路径也在此拦:空正文不建文档
                MuseToast.show(context.getString(R.string.knowledge_import_no_text))
                return false
            }
            val fileType = when {
                lowerName.endsWith(".md") || lowerName.endsWith(".markdown") -> "md"
                lowerName.endsWith(".pdf") -> "pdf"
                lowerName.endsWith(".docx") -> "docx"
                lowerName.endsWith(".xlsx") -> "xlsx"
                lowerName.endsWith(".epub") -> "epub"
                lowerName.endsWith(".pptx") -> "pptx"
                lowerName.endsWith(".csv") -> "csv"
                lowerName.endsWith(".json") -> "json"
                lowerName.endsWith(".png") || lowerName.endsWith(".jpg") ||
                    lowerName.endsWith(".jpeg") || lowerName.endsWith(".gif") -> "ocr"
                else -> "txt"
            }
            val docId = "doc-$now"
            createdDocId = docId
            // L-KUI1: 提取常量,截断时记录日志提示
            val truncatedContent = if (content.length > MAX_CONTENT_LENGTH) {
                Logger.w("KnowledgeScreen", "内容超过 $MAX_CONTENT_LENGTH 字符,已截断(原 ${content.length} 字)")
                content.take(MAX_CONTENT_LENGTH)
            } else {
                content
            }
            // 解析工件在首次落库前生成:docId/revisionId/contentHash 一起固定,后续不可变。
            val parsedContentHash = parsedBlocks?.let { RagService.computeContentHash(content) }
            val parsedArtifact = parsedBlocks?.let { blocks ->
                val stableHash = checkNotNull(parsedContentHash) { "解析正文 hash 缺失: $docId" }
                KnowledgeParsedArtifact.of(
                    docId = docId,
                    revisionId = "rev-$docId-1-${stableHash.take(8)}",
                    coverage = parsedCoverage,
                    blocks = blocks,
                )
            }
            val coverageMetadata = withParseCoverage("{}", parsedCoverage, parsedCoverageNote)
            val initialMetadata = parsedArtifact?.let { KnowledgeParsedArtifact.attach(coverageMetadata, it) }
                ?: coverageMetadata
            val savedArtifact = parsedArtifact?.takeIf { initialMetadata != coverageMetadata }
            dao.upsert(
                KnowledgeFolderBrowser.withFolderPath(
                    KnowledgeDocEntity(
                        id = docId,
                        title = fileName,
                        content = truncatedContent,
                        filePath = uri.toString(),
                        fileType = fileType,
                        createdAt = now,
                        updatedAt = now,
                        // F-31: 写入导入时选定的目标知识库(空串 → 默认知识库)
                        kbId = targetKbId,
                        // 覆盖度写进 metadata_json(不新增 Room 列):UI 靠它显示「部分导入」
                        metadataJson = initialMetadata,
                    ),
                    folderPath,
                ),
            )
            // v1.54: 自动分块 + 生成 embedding 向量索引
            importProgress = context.getString(R.string.knowledge_chunking)
            val ragConfig = parserConfig
            // v1.103: 不再静默吞异常。失败时把原因拼进 toast,
            // 让用户知道为什么没建索引(网络/模型名/Provider 不兼容等),而不是只看到"已导入但未索引"。
            var indexError: Throwable? = null
            var indexErrorMsg: String? = null
            val indexResult = resultOf {
                if (savedArtifact == null) {
                    ragService.indexDocumentStreamed(
                        docId = docId,
                        textPieces = kotlinx.coroutines.flow.flow {
                            content.chunked(RagService.STREAM_WINDOW_CHARS).forEach { emit(it) }
                        },
                        ragConfig = ragConfig,
                    )
                } else {
                    ragService.indexDocumentSegmented(
                        docId = docId,
                        segments = savedArtifact.blocks.map { block ->
                            block.text to KnowledgeParsedArtifact.locator(block)
                        },
                        ragConfig = ragConfig,
                    )
                }
            }.onError { msg, t ->
                indexErrorMsg = msg
                indexError = t
            }
            val chunkCount = indexResult.getOrNull()
            if (chunkCount != null && chunkCount > 0) {
                // 更新文档的分块数和 embedding 模型
                val modelKey = io.zer0.muse.rag.RagConfig.embeddingModelKey(ragConfig)
                val boundHash = parsedContentHash ?: io.zer0.muse.rag.RagService.computeContentHash(content)
                val savedDoc = dao.getById(docId) ?: error("document vanished after import: $docId")
                dao.upsert(
                    savedDoc.copy(
                        chunkCount = chunkCount,
                        embeddingModel = modelKey,
                        // Hash the complete extracted text, not the DB preview, so reindexing can
                        // distinguish truncated content instead of silently treating it as canonical.
                        contentHash = boundHash,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                // F-33: 记录本次索引用到的 embedding 配置,供切换检测
                scope.launch { settings.saveLastEmbeddingModelKey(modelKey) }
                browsingKbId = targetKbId
                currentFolderPath = folderPath
                if (parsedCoverage == io.zer0.muse.knowledge.ingest.ParseCoverage.PARTIAL) {
                    // 部分导入必须让用户看见:索引存在但内容不全,检索会缺一块
                    MuseToast.show(
                        context.getString(
                            R.string.knowledge_import_partial,
                            fileName,
                            chunkCount,
                            parsedCoverageNote.ifBlank { context.getString(R.string.knowledge_doc_partial_badge) },
                        ),
                    )
                } else {
                    MuseToast.show(context.getString(R.string.knowledge_imported_indexed, fileName, chunkCount))
                }
                true
            } else {
                // 索引失败/零块:不能留一个 0 chunk 的幽灵文档
                cleanupFailedImport(docId)
                createdDocId = null
                val reason = indexErrorMsg?.take(100)
                val msg = if (reason.isNullOrBlank()) {
                    context.getString(R.string.knowledge_imported_no_index, fileName)
                } else {
                    "${context.getString(R.string.knowledge_imported_no_index, fileName)}\n" +
                        context.getString(R.string.knowledge_index_error_reason, reason)
                }
                MuseToast.show(msg)
                Logger.w("KnowledgeScreen", "indexDocument failed for $fileName", indexError)
                false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // v1.67-B: 用户取消导入,清理半成品文档 + 已生成的分块
            createdDocId?.let { id -> cleanupFailedImport(id) }
            MuseToast.show(context.getString(R.string.knowledge_import_cancelled))
            throw e
        } catch (e: java.io.IOException) {
            // 文本流式路径的 IO 失败此前会直接冒到外层,已写入的文档行就成了 0 chunk 幽灵
            createdDocId?.let { id -> cleanupFailedImport(id) }
            MuseToast.show(context.getString(R.string.knowledge_import_failed_read))
            false
        } catch (e: Exception) {
            createdDocId?.let { id -> cleanupFailedImport(id) }
            MuseToast.show(context.getString(R.string.knowledge_import_failed, e.message?.take(80) ?: ""))
            false
        }
    }

    /**
     * 一次导入的执行体：逐文件导入 + 进度 + 汇总。
     *
     * 抽出来是因为「先选文件」之后有两条入口都会走到这里：
     * 压缩包直接开始，普通文件则要先经过目标库对话框。
     */
    fun startImport(uris: List<Uri>, targetKbId: String, targetFolderPath: String?) {
        importJob = scope.launch {
            importing = true
            var succeeded = 0
            var failed = 0
            try {
                uris.forEachIndexed { index, uri ->
                    importProgress = context.getString(R.string.knowledge_import_batch_progress, index + 1, uris.size)
                    persistKnowledgeUriReadPermission(context, uri)
                    if (importOneDocument(uri, targetKbId, targetFolderPath)) succeeded++ else failed++
                }
            } finally {
                importing = false
                importProgress = ""
                importJob = null
                importTargetFolderPath = ""
            }
            // 只选了一个文件时保持原体验,不弹汇总
            if (uris.size > 1) {
                MuseToast.show(context.getString(R.string.knowledge_import_batch_done, succeeded, failed))
            }
        }
    }

    // v2.6.x: 导入支持多选批量。目标知识库/文件夹在启动前算好,避免逐文件重算。
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val targetKbId = importTargetKbId.ifBlank { "default" }
        val targetFolderPath = importTargetFolderPath
        // 压缩包自带一套完整资料，直接解压成它自己的新库，不必先问放哪；
        // 普通文件才需要问「进哪个库」。
        if (uris.all { uri -> isArchiveUri(context, uri) }) {
            startImport(uris, targetKbId = "", targetFolderPath = null)
        } else if (importTargetKbId.isNotBlank()) {
            startImport(uris, targetKbId, targetFolderPath)
        } else {
            pendingImportUris = uris
            showImportTargetDialog = true
        }
    }

    /**
     * 目标库确定之后接着导入。
     *
     * 两条来源：①用户从文件选择器选完普通文件、刚在对话框里选了库 —— 用 pendingImportUris 直接开始；
     * ②老路径：对话框是在拉选择器之前弹的 —— 那就继续拉选择器。两种情况都要能走通。
     */
    fun continueImportAfterTargetChosen() {
        val pending = pendingImportUris
        pendingImportUris = emptyList()
        if (pending.isNotEmpty()) {
            startImport(pending, importTargetKbId.ifBlank { "default" }, importTargetFolderPath)
        } else {
            importLauncher.launchSafely(arrayOf("*/*"), context)
        }
    }

    /**
     * 为单文档重索引恢复原始内容。
     *
     * 大文档的 [KnowledgeDocEntity.content] 只是预览；content:// / file:// 来源仍可
     * 重新读取，压缩包内部条目等不可恢复来源则让 RagService 给出明确失败原因。
     */
    suspend fun originalDocumentContent(doc: KnowledgeDocEntity, ragConfig: io.zer0.muse.rag.RagConfig): Flow<String>? {
        val path = doc.filePath
        if (!path.startsWith("content://") && !path.startsWith("file://")) return null
        val uri = path.toUri()
        return when (doc.fileType.lowercase(Locale.ROOT)) {
            // 重索引与导入同一条解析链：截断标记不进 chunk，非 COMPLETE 不得当成完整正文
            "pdf", "docx", "epub", "pptx", "xlsx" -> flow {
                val outcome = documentParserAdapter.parseToOutcome(
                    uri = uri,
                    context = context,
                    fileName = doc.title,
                    parserType = ragConfig.documentParserType,
                    cloudEndpoint = ragConfig.cloudParserEndpoint,
                    mineruEndpoint = ragConfig.mineruEndpoint,
                    mineruToken = ragConfig.mineruToken,
                )
                when (outcome.coverage) {
                    io.zer0.muse.knowledge.ingest.ParseCoverage.FAILED ->
                        error(outcome.error.ifBlank { context.getString(R.string.knowledge_source_unavailable) })
                    io.zer0.muse.knowledge.ingest.ParseCoverage.NO_TEXT ->
                        error(context.getString(R.string.knowledge_import_no_text))
                    io.zer0.muse.knowledge.ingest.ParseCoverage.PARTIAL,
                    io.zer0.muse.knowledge.ingest.ParseCoverage.COMPLETE,
                    -> {
                        val text = outcome.blocks.joinToString("\n") { it.text }
                        if (text.isNotBlank()) emit(text)
                    }
                }
            }.flowOn(Dispatchers.IO)

            "ocr" -> flow {
                val recognized = ocrManager.recognize(uri, context)
                if (recognized.isNotBlank()) emit(recognized)
            }.flowOn(Dispatchers.IO)

            else -> flow {
                val input = context.contentResolver.openInputStream(uri)
                    ?: error(context.getString(R.string.knowledge_source_unavailable))
                input.use { stream ->
                    stream.bufferedReader().use { reader ->
                        val buffer = CharArray(64 * 1024)
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            if (count > 0) emit(String(buffer, 0, count))
                        }
                    }
                }
            }.flowOn(Dispatchers.IO)
        }
    }

    // v1.67-A: 重新索引已有文档(更换 embedding 模型后或索引失败时可用)
    fun reindexDoc(doc: KnowledgeDocEntity) {
        reindexTarget = doc
        reindexing = true
        reindexDialogVisible = true
        reindexProgress = context.getString(R.string.knowledge_reindex_progress)
        scope.launch {
            try {
                // M-KUI1: 移除 runCatching,改为 try-catch 并重抛 CancellationException
                val ragConfig = try {
                    settings.getRagConfig()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: java.io.IOException) {
                    Logger.w("KnowledgeScreen", "读取 RAG 配置失败: ${e.message}")
                    io.zer0.muse.rag.RagConfig()
                }
                val storedArtifact = KnowledgeParsedArtifact.read(doc.metadataJson)
                val chunkCount = if (storedArtifact != null && KnowledgeParsedArtifact.matchesDocument(storedArtifact, doc)) {
                    ragService.reindexFromArtifact(
                        docId = doc.id,
                        segments = storedArtifact.blocks.map { block ->
                            block.text to KnowledgeParsedArtifact.locator(block)
                        },
                        ragConfig = ragConfig,
                        expectedContentHash = storedArtifact.contentHash,
                    )
                } else {
                    ragService.reindexDocument(
                        docId = doc.id,
                        ragConfig = ragConfig,
                        sourceContentProvider = { sourceDoc ->
                            originalDocumentContent(sourceDoc, ragConfig)
                        },
                    )
                }
                if (chunkCount > 0) {
                    // F-33: 重索引后更新"最近一次索引用到的 embedding 配置"
                    scope.launch { settings.saveLastEmbeddingModelKey(io.zer0.muse.rag.RagConfig.embeddingModelKey(ragConfig)) }
                    MuseToast.show(context.getString(R.string.knowledge_reindexed, doc.title, chunkCount))
                } else {
                    MuseToast.show(context.getString(R.string.knowledge_reindex_failed, doc.title))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                MuseToast.show(context.getString(R.string.knowledge_reindex_failed, e.message?.take(80) ?: ""))
            } finally {
                reindexing = false
                reindexDialogVisible = false
                reindexProgress = ""
                reindexTarget = null
            }
        }
    }

    // R-UI-01: 修复/重建 FTS 索引(清影子表重建 + 全量重索引当前文档)
    fun repairKnowledgeFts() {
        reindexTarget = null
        reindexing = true
        reindexDialogVisible = true
        reindexProgress = context.getString(R.string.knowledge_repairing)
        scope.launch {
            try {
                val ragConfig = try {
                    settings.getRagConfig()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: java.io.IOException) {
                    Logger.w("KnowledgeScreen", "读取 RAG 配置失败: ${e.message}")
                    io.zer0.muse.rag.RagConfig()
                }
                val failures = ragService.repairKnowledgeFtsIndex(ragConfig) { current, total ->
                    reindexProgress = context.getString(R.string.knowledge_generating_vector, current, total)
                }
                // F-33: 全量重索引完成后更新"最近一次索引用到的 embedding 配置",消除"建议重索引"预警
                scope.launch { settings.saveLastEmbeddingModelKey(io.zer0.muse.rag.RagConfig.embeddingModelKey(ragConfig)) }
                if (failures.isEmpty()) {
                    MuseToast.show(context.getString(R.string.knowledge_fts_repaired))
                } else {
                    // P2-11 修复（审计报告）: 旧实现只提示「N 篇失败」，不告诉原因，
                    // 真正的错误（如 HTTP 402 余额不足）只进 logcat，用户无从行动。
                    // 聚合去重后展示前两条原因。
                    val reasons = failures.values
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .take(2)
                        .joinToString("；")
                        .take(160)
                    val msg = if (reasons.isBlank()) {
                        context.getString(R.string.knowledge_fts_repaired_partial, failures.size)
                    } else {
                        context.getString(R.string.knowledge_fts_repaired_partial_with_reason, failures.size, reasons)
                    }
                    MuseToast.show(msg)
                    Logger.w("KnowledgeScreen", "重索引失败 ${failures.size} 篇，原因: $reasons")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                MuseToast.show(context.getString(R.string.knowledge_fts_repair_failed, e.message?.take(80) ?: ""))
            } finally {
                reindexing = false
                reindexDialogVisible = false
                reindexProgress = ""
                reindexTarget = null
            }
        }
    }

    /**
     * v1.0.53: AI 生成封面并写回文档 frontmatter。
     *
     * 流程: CoverGenerator 生图入库 → FrontmatterParser.withCover 写回 →
     * dao.upsert 持久化 → 刷新列表。生成失败 Toast 提示,不残留状态。
     */
    fun generateCoverFor(doc: KnowledgeDocEntity) {
        if (generatingCover) return
        generatingCover = true
        scope.launch {
            try {
                var failureMsg: String? = null
                var missingImageProvider = false
                val item = coverGenerator.generateCover(
                    title = doc.title,
                    description = doc.content.take(200),
                ).onError { message, cause ->
                    failureMsg = message
                    missingImageProvider = cause is CoverImageProviderUnavailableException
                }.getOrNull()
                if (item == null) {
                    MuseToast.show(
                        context.getString(
                            if (missingImageProvider) {
                                R.string.cover_generate_no_provider
                            } else {
                                R.string.cover_generate_failed
                            },
                            failureMsg?.take(60) ?: "",
                        ),
                    )
                    return@launch
                }
                // 写回 frontmatter(covers/ 相对路径)
                val newContent = io.zer0.muse.common.markdown.FrontmatterParser.withCover(
                    doc.content,
                    "covers/${item.fileName}",
                )
                val sourceWasComplete = doc.contentHash.isNotBlank() &&
                    doc.contentHash == io.zer0.muse.rag.RagService.computeContentHash(doc.content)
                dao.upsert(
                    doc.copy(
                        content = newContent,
                        // Do not turn a preview into a false claim that it contains the full source.
                        contentHash = if (sourceWasComplete) {
                            io.zer0.muse.rag.RagService.computeContentHash(newContent)
                        } else {
                            doc.contentHash
                        },
                        // 封面写回也改变了正文;旧解析块的定位不再代表当前版本。
                        metadataJson = KnowledgeParsedArtifact.markStale(doc.metadataJson),
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                MuseToast.show(context.getString(R.string.cover_applied))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                MuseToast.show(context.getString(R.string.cover_generate_failed, e.message?.take(60) ?: ""))
            } finally {
                generatingCover = false
            }
        }
    }

    // v2.5.0 fix: 系统返回手势与顶栏返回键同层退出 —— 搜索 > 文件夹上一级 > KB 列表 > 退出知识库。
    // 此前文件夹/KB 视图内没有接 BackHandler，系统手势直接退出整个知识库页面。
    BackHandler(enabled = true) {
        when {
            searchQuery.isNotBlank() -> searchQuery = ""
            currentFolderPath.isNotBlank() -> currentFolderPath = KnowledgeFolderBrowser.parent(currentFolderPath)
            browsingKbId != null -> browsingKbId = null
            else -> onBack()
        }
    }

    io.zer0.muse.ui.common.surface.MusePageScaffold(
        topBar = {
            MuseTopBar(
                title = stringResource(R.string.knowledge_title),
                onBack = {
                    when {
                        searchQuery.isNotBlank() -> searchQuery = ""
                        currentFolderPath.isNotBlank() -> currentFolderPath = KnowledgeFolderBrowser.parent(currentFolderPath)
                        browsingKbId != null -> browsingKbId = null
                        else -> onBack()
                    }
                },
                largeTitle = true,
                actions = {
                    // v2.4.6: 新建知识库(顶层视图时可用)
                    if (browsingKbId == null) {
                        MuseTactileButton(
                            icon = MuseIcons.plus,
                            onClick = { creatingKb = true },
                            contentDescription = stringResource(R.string.kb_manage_create),
                        )
                    }
                    // v1.66: 排序切换入口(动作弹窗)
                    MuseTactileButton(
                        icon = MuseIcons.sort,
                        onClick = { showSortMenu = true },
                        contentDescription = stringResource(R.string.knowledge_sort),
                    )
                    MuseTactileButton(
                        icon = MuseIcons.refresh,
                        onClick = { repairKnowledgeFts() },
                        contentDescription = stringResource(R.string.knowledge_repair_index),
                        tint = if (reindexing) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        enabled = !reindexing,
                    )
                },
            )
        },
        floatingActionButton = {
            MuseFloatingButton(
                icon = MuseIcons.plus,
                // 先选文件，选完再看类型：
                //  - 压缩包自带一个完整资料集 → 直接解压成它自己的新库，不问你放哪；
                //  - 单个/多个普通文件 → 才需要问一句要进哪个库。
                // 原来反着来（先问库再选文件），导入压缩包时那个问题纯属多余。
                onClick = {
                    if (!importing) {
                        importLauncher.launchSafely(arrayOf("*/*"), context)
                    }
                },
                contentDescription = stringResource(R.string.knowledge_import),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = MusePaddings.screen),
        ) {
            // 凹槽式搜索栏(surfaceVariant 背景 + 无框输入 + 圆角 + 搜索/清空图标)
            Surface(
                shape = MuseShapes.semiLarge,
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = MuseIcons.search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = stringResource(R.string.knowledge_search_placeholder),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (searchQuery.isNotEmpty()) {
                        MuseTactileButton(
                            icon = MuseIcons.x,
                            onClick = { searchQuery = "" },
                            contentDescription = stringResource(R.string.common_clear),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            size = 48.dp,
                            iconSize = 18.dp,
                        )
                    }
                }
            }
            Spacer(Modifier.height(MusePaddings.itemGap))

            // F-33: embedding 模型已切换 → 提示条 + 一键重新索引(复用 repairKnowledgeFts 全量重索)
            if (embeddingMigrated && !reindexing) {
                androidx.compose.material3.Surface(
                    shape = MuseShapes.semiLarge,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            MuseIcons.info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.knowledge_embedding_migrated),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        MuseCapsuleButton(
                            text = stringResource(R.string.knowledge_reindex),
                            onClick = { repairKnowledgeFts() },
                            enabled = !reindexing,
                            fillWidth = false,
                        )
                    }
                }
                Spacer(Modifier.height(MusePaddings.itemGap))
            }

            PullToRefreshBox(
                isRefreshing = isRefreshing,
                onRefresh = { refreshKey++ },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val docsList = docs
                // v2.x: 动效补齐 — 加载/错误/空/列表四态切换走令牌淡入淡出
                val knowledgeContentState = when {
                    docsLoadError != null && docsList.isNullOrEmpty() -> 0
                    docsList == null -> 1
                    else -> 2
                }
                Crossfade(
                    targetState = knowledgeContentState,
                    animationSpec = MuseMotion.tween(MuseAnimation.NORMAL_MS),
                    label = "knowledgeContent",
                    modifier = Modifier.fillMaxSize(),
                ) { kind ->
                    when (kind) {
                        0 -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                MuseErrorStateBox(
                                    message = docsLoadError.orEmpty(),
                                    onRetry = {
                                        docsLoadError = null
                                        docsRetryKey++
                                    },
                                )
                            }
                        }
                        1 -> {
                            // v1.0.62: 首次加载中显示转圈指示器
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                MuseSpinner()
                            }
                        }
                        else -> {
                            // v0.43: 隐藏开发文档(isInternal=true 的内部文档只供 LLM 通过 knowledge_search 查询,不向用户展示)
                            // v1.133: 改用 isInternal 字段判断(替代原 fileType="devdoc" 硬编码,与 MIGRATION_38_39 标记一致)
                            // v1.66: 按 sortMode 排序(DAO 仅 updated_at DESC,其余维度在 UI 排序)
                            // M-Kn1: 用 remember 缓存 filter+sort 结果,避免每次重组都重算
                            val visibleDocs = remember(docsList, sortMode) {
                                docsList.orEmpty()
                                    .filterNot { it.isInternal }
                                    .sortedWith(sortMode.comparator)
                            }
                            val searching = searchQuery.isNotBlank()
                            val selectedKb = browsingKbId
                            val kbDocs = remember(visibleDocs, selectedKb) {
                                if (selectedKb == null) emptyList() else visibleDocs.filter { it.kbId == selectedKb }
                            }
                            val childFolders = remember(kbDocs, currentFolderPath, searching, explicitFolders) {
                                if (selectedKb == null || searching) {
                                    emptyList()
                                } else {
                                    // v2.4.6: 合并"从文档推导的子文件夹"与"显式文件夹表里的空文件夹",
                                    // 使没有文档的文件夹也能显示。
                                    val fromDocs = KnowledgeFolderBrowser.childFolders(kbDocs, currentFolderPath)
                                    val parentPrefix =
                                        if (currentFolderPath.isEmpty()) "" else "$currentFolderPath/"
                                    val explicitChildren = explicitFolders.mapNotNull { f ->
                                        val p = KnowledgeFolderBrowser.normalize(f.path)
                                        if (p.isEmpty() || p == currentFolderPath) return@mapNotNull null
                                        if (!p.startsWith(parentPrefix)) return@mapNotNull null
                                        val childName = p.removePrefix(parentPrefix).substringBefore('/')
                                        if (childName.isBlank()) return@mapNotNull null
                                        val childPath =
                                            if (currentFolderPath.isEmpty()) childName else "$currentFolderPath/$childName"
                                        KnowledgeFolderBrowser.Folder(name = childName, path = childPath, documentCount = 0)
                                    }
                                    (fromDocs + explicitChildren)
                                        .distinctBy { it.path }
                                        .sortedBy { it.name.lowercase() }
                                }
                            }
                            val folderFiles = remember(kbDocs, currentFolderPath, visibleDocs, searching) {
                                if (searching) {
                                    visibleDocs
                                } else {
                                    KnowledgeFolderBrowser.documentsInFolder(kbDocs, currentFolderPath)
                                        .sortedWith(sortMode.comparator)
                                }
                            }
                            when {
                                searching && visibleDocs.isEmpty() -> MuseEmptyState(
                                    icon = MuseIcons.fileText,
                                    title = stringResource(R.string.knowledge_no_match_title),
                                )
                                !searching && selectedKb == null -> {
                                    if (kbs.isEmpty()) {
                                        MuseEmptyState(
                                            icon = MuseIcons.bookOpen,
                                            title = stringResource(R.string.knowledge_empty_title),
                                        )
                                    } else {
                                        LazyColumn(
                                            verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                                            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 80.dp),
                                        ) {
                                            // v2.4.6: 顶层 = 知识库列表(知识库即根、文件夹为子目录)
                                            items(kbs, key = { it.id }) { kb ->
                                                Box(museAnimateItem()) {
                                                    KbRow(
                                                        kb = kb,
                                                        actions = KbRowActions(
                                                            onOpen = {
                                                                browsingKbId = kb.id
                                                                currentFolderPath = ""
                                                            },
                                                            onEdit = { editingKb = kb },
                                                            onDelete = { deletingKb = kb },
                                                            onReindex = { reindexConfirmKb = kb },
                                                            onAddDocument = {
                                                                importTargetKbId = kb.id
                                                                importTargetFolderPath = ""
                                                                showImportTargetDialog = true
                                                            },
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                !searching && childFolders.isEmpty() && folderFiles.isEmpty() -> MuseEmptyState(
                                    icon = MuseIcons.folder,
                                    title = stringResource(R.string.knowledge_empty_title),
                                )
                                else -> {
                                    LazyColumn(
                                        verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                                        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 80.dp),
                                    ) {
                                        if (!searching && selectedKb != null) {
                                            item(key = "folder-path") {
                                                val kbName = kbs.firstOrNull { it.id == selectedKb }?.name ?: selectedKb
                                                val displayPath = listOf(kbName, currentFolderPath)
                                                    .filter { it.isNotBlank() }
                                                    .joinToString(" / ")
                                                Text(
                                                    displayPath,
                                                    modifier = Modifier.padding(vertical = MusePaddings.tightGap),
                                                    style = MaterialTheme.typography.titleSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            item(key = "folder-help") {
                                                Text(
                                                    text = stringResource(R.string.knowledge_folder_browser_hint),
                                                    modifier = Modifier.padding(vertical = MusePaddings.tightGap),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            items(childFolders, key = { "folder:${it.path}" }) { folder ->
                                                Box(museAnimateItem()) {
                                                    KnowledgeFolderCard(
                                                        title = folder.name,
                                                        detail = stringResource(R.string.knowledge_folder_item_files, folder.documentCount),
                                                        onClick = { currentFolderPath = folder.path },
                                                        // v2.4.6: 重命名 = 改路径末段;删除 = 含子路径递归删
                                                        onRename = { renamingFolder = folder.path },
                                                        onDelete = { deletingFolder = folder.path },
                                                    )
                                                }
                                            }
                                            // v2.4.6: 新建文件夹入口(放在子文件夹之后)
                                            item(key = "new-folder") {
                                                NewFolderRow(onClick = { creatingFolder = true })
                                            }
                                        }
                                        items(folderFiles, key = { it.id }) { doc ->
                                            Box(museAnimateItem()) {
                                                Column {
                                                    DocCard(
                                                        doc = doc,
                                                        highlight = searchQuery.takeIf { it.isNotBlank() },
                                                        onClick = { detailTarget = doc },
                                                        onDelete = {
                                                            // 等真删完再提示：删除失败时弹「已删除」会让用户以为清干净了,
                                                            // 文档其实还在列表里。
                                                            scope.launch {
                                                                resultOf { ragService.deleteDocument(doc.id) }
                                                                    .onSuccess {
                                                                        MuseToast.show(context.getString(R.string.knowledge_deleted))
                                                                    }
                                                                    .onError { message, error ->
                                                                        Logger.w(
                                                                            "KnowledgeScreen",
                                                                            "删除文档失败: ${doc.id}: $message",
                                                                            error,
                                                                        )
                                                                        MuseToast.show(
                                                                            context.getString(
                                                                                R.string.knowledge_delete_failed_reason,
                                                                                message.take(80).ifBlank {
                                                                                    context.getString(R.string.common_load_failed)
                                                                                },
                                                                            ),
                                                                        )
                                                                    }
                                                            }
                                                        },
                                                    )
                                                    // 部分导入必须在列表上看得见:索引存在但内容不全,
                                                    // 只靠导入时那一条 toast,过一会儿就没人记得了。
                                                    if (
                                                        parseCoverageOf(doc.metadataJson) ==
                                                        io.zer0.muse.knowledge.ingest.ParseCoverage.PARTIAL
                                                    ) {
                                                        Text(
                                                            text = stringResource(R.string.knowledge_doc_partial_badge),
                                                            modifier = Modifier.padding(
                                                                start = MuseSpacing.sm,
                                                                top = MuseSpacing.xs,
                                                            ),
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.error,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    detailTarget?.let { doc ->
        DocDetailDialog(
            doc = doc,
            onDismiss = { detailTarget = null },
            onReindex = { reindexDoc(doc) },
            onOpenCoverManager = onOpenCoverManager,
            onGenerateCover = { generateCoverFor(doc) },
            generatingCover = generatingCover,
            // F-32: 重命名 / 编辑正文入口
            onRename = { renameTarget = doc },
            onEditContent = { editContentTarget = doc },
            onMoveToFolder = {
                detailTarget = null
                moveFolderTarget = doc
            },
        )
    }

    moveFolderTarget?.let { doc ->
        var destination by remember(doc.id) { mutableStateOf(KnowledgeFolderBrowser.folderPath(doc)) }
        var moveInProgress by remember(doc.id) { mutableStateOf(false) }
        MuseDialog(
            onDismissRequest = { if (!moveInProgress) moveFolderTarget = null },
            title = stringResource(R.string.knowledge_move_folder_title),
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap)) {
                    SettingField(
                        label = stringResource(R.string.knowledge_move_to_folder),
                        value = destination,
                        onValueChange = { destination = it },
                    )
                    Text(
                        text = stringResource(R.string.knowledge_move_folder_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmText = stringResource(
                if (moveInProgress) R.string.knowledge_move_saving else R.string.common_save,
            ),
            confirmEnabled = !moveInProgress,
            onConfirm = {
                val targetPath = KnowledgeFolderBrowser.normalize(destination)
                if (!moveInProgress) {
                    moveInProgress = true
                    scope.launch {
                        resultOf {
                            dao.upsert(
                                KnowledgeFolderBrowser.withFolderPath(doc, targetPath)
                                    .copy(updatedAt = System.currentTimeMillis()),
                            )
                        }.onSuccess {
                            browsingKbId = doc.kbId
                            currentFolderPath = targetPath
                            refreshKey++
                            moveFolderTarget = null
                            MuseToast.show(context.getString(R.string.knowledge_move_success))
                        }.onError { message, error ->
                            moveInProgress = false
                            Logger.w("KnowledgeScreen", "移动文档到文件夹失败: $message", error)
                            MuseToast.show(
                                context.getString(
                                    R.string.knowledge_move_failed,
                                    message.take(80).ifBlank { context.getString(R.string.common_load_failed) },
                                ),
                            )
                        }
                    }
                }
            },
            dismissText = if (moveInProgress) null else stringResource(R.string.common_cancel),
            onDismiss = { if (!moveInProgress) moveFolderTarget = null },
        )
    }

    // F-32: 重命名对话框(保存到文档 title)
    renameTarget?.let { doc ->
        var newTitle by remember(doc.id) { mutableStateOf(doc.title.trim()) }
        MuseDialog(
            onDismissRequest = { renameTarget = null },
            title = stringResource(R.string.knowledge_rename_doc),
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap)) {
                    SettingField(
                        label = stringResource(R.string.knowledge_rename_new_title),
                        value = newTitle,
                        onValueChange = { newTitle = it },
                    )
                }
            },
            confirmText = stringResource(R.string.common_save),
            onConfirm = {
                val trimmed = newTitle.trim()
                if (trimmed.isNotBlank() && trimmed != doc.title) {
                    scope.launch {
                        dao.upsert(doc.copy(title = trimmed, updatedAt = System.currentTimeMillis()))
                        MuseToast.show(context.getString(R.string.knowledge_renamed, trimmed))
                    }
                }
                renameTarget = null
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { renameTarget = null },
        )
    }

    // F-32: 正文编辑对话框(文本型文档)— 更新 content 并提示"保存后重新索引生效"
    editContentTarget?.let { doc ->
        var draft by remember(doc.id) { mutableStateOf(doc.content) }
        var saving by remember(doc.id) { mutableStateOf(false) }
        MuseDialog(
            onDismissRequest = {
                if (!saving) editContentTarget = null
            },
            title = stringResource(R.string.knowledge_edit_content),
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap)) {
                    Text(
                        stringResource(R.string.knowledge_edit_content_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 160.dp, max = 320.dp)
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant,
                                MuseShapes.small,
                            )
                            .padding(10.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                    )
                }
            },
            confirmText = stringResource(R.string.knowledge_edit_save_reindex),
            onConfirm = {
                saving = true
                scope.launch {
                    val newContent = draft
                    dao.upsert(
                        doc.copy(
                            content = newContent,
                            // Saving the editor makes this text the new authoritative document content.
                            contentHash = io.zer0.muse.rag.RagService.computeContentHash(newContent),
                            metadataJson = KnowledgeParsedArtifact.markStale(doc.metadataJson),
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                    try {
                        val ragConfig = try {
                            settings.getRagConfig()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: java.io.IOException) {
                            io.zer0.muse.rag.RagConfig()
                        }
                        val chunkCount = ragService.indexDocument(doc.id, newContent, ragConfig)
                        if (chunkCount > 0) {
                            dao.upsert(
                                (dao.getById(doc.id) ?: doc).copy(
                                    chunkCount = chunkCount,
                                    updatedAt = System.currentTimeMillis(),
                                ),
                            )
                        }
                        // F-33: 正文变更重索后记录本次 embedding 配置
                        scope.launch { settings.saveLastEmbeddingModelKey(io.zer0.muse.rag.RagConfig.embeddingModelKey(ragConfig)) }
                        MuseToast.show(context.getString(R.string.knowledge_content_edited))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        MuseToast.show(context.getString(R.string.knowledge_reindex_failed, e.message?.take(80) ?: ""))
                    } finally {
                        saving = false
                        editContentTarget = null
                    }
                }
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { if (!saving) editContentTarget = null },
        )
    }

    // 取消要二次确认：导入几十上百个文件时，手指蹭到对话框外面就会把整批掐掉，
    // 而已经写进去的那些行不会回滚 —— 用户看到「取消了」，却不知道有一部分其实进去了。
    var confirmCancelImport by remember { mutableStateOf(false) }

    if (importing) {
        MuseDialog(
            // 点外面/按返回不再直接取消，先问一句
            onDismissRequest = { confirmCancelImport = true },
            title = stringResource(R.string.knowledge_importing),
            content = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    MuseSpinner(
                        size = 28.dp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        importProgress.ifBlank { stringResource(R.string.knowledge_reading_default) },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmText = stringResource(R.string.common_cancel),
            onConfirm = { confirmCancelImport = true },
            dismissText = null,
        )
    }

    if (confirmCancelImport) {
        MuseDialog(
            onDismissRequest = { confirmCancelImport = false },
            title = stringResource(R.string.knowledge_import_cancel_title),
            content = {
                Text(
                    text = stringResource(R.string.knowledge_import_cancel_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmText = stringResource(R.string.knowledge_import_cancel_confirm),
            onConfirm = {
                confirmCancelImport = false
                importJob?.cancel()
            },
            dismissText = stringResource(R.string.common_continue),
            onDismiss = { confirmCancelImport = false },
        )
    }

    // v1.0.47 P7-3: 文件过大友好提示弹窗
    fileSizeWarning?.let { (actual, limit) ->
        MuseDialog(
            onDismissRequest = { fileSizeWarning = null },
            title = stringResource(R.string.knowledge_file_too_large_title),
            content = {
                Text(
                    text = stringResource(R.string.knowledge_file_too_large_msg, actual, limit),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmText = stringResource(R.string.common_got_it),
            onConfirm = { fileSizeWarning = null },
            dismissText = null,
        )
    }

    // v1.67-A: 重新索引进度弹窗
    if (reindexDialogVisible) {
        MuseDialog(
            // 关闭的只是进度展示，重建任务继续运行，避免返回键被空回调吞掉。
            onDismissRequest = { reindexDialogVisible = false },
            title = stringResource(R.string.knowledge_reindexing),
            content = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    MuseSpinner(
                        size = 28.dp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        reindexProgress.ifBlank { stringResource(R.string.knowledge_reindexing_default) },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            // 不可中断,无按钮(onConfirm=null 隐藏主按钮,dismissText=null 隐藏次按钮)
            onConfirm = null,
            dismissText = null,
        )
    }

    // F-31: 导入目标知识库选择对话框 — 选完目标 KB 后调起文件选择器
    if (showImportTargetDialog) {
        MuseDialog(
            onDismissRequest = { showImportTargetDialog = false },
            title = stringResource(R.string.knowledge_import_target_title),
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
                ) {
                    Surface(
                        onClick = {
                            importTargetKbId = "default"
                            importTargetFolderPath =
                                KnowledgeFolderBrowser.importFolderPath(
                                    targetKbId = importTargetKbId,
                                    browsingKbId = browsingKbId,
                                    currentFolderPath = currentFolderPath,
                                    searchQuery = searchQuery,
                                )
                            showImportTargetDialog = false
                            continueImportAfterTargetChosen()
                        },
                        shape = MuseShapes.semiLarge,
                        color = if (importTargetKbId == "default" || importTargetKbId.isEmpty()) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = MusePaddings.contentGap, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.knowledge_import_target_default),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                                // LAYOUT-01: Row 内文本取宽 + 限行，防放大字号下逐字换行
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(MuseIcons.folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                    kbs.forEach { kb ->
                        val selected = importTargetKbId == kb.id
                        Surface(
                            onClick = {
                                importTargetKbId = kb.id
                                importTargetFolderPath =
                                    KnowledgeFolderBrowser.importFolderPath(
                                        targetKbId = importTargetKbId,
                                        browsingKbId = browsingKbId,
                                        currentFolderPath = currentFolderPath,
                                        searchQuery = searchQuery,
                                    )
                                showImportTargetDialog = false
                                continueImportAfterTargetChosen()
                            },
                            shape = MuseShapes.semiLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = MusePaddings.contentGap, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = kb.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                    // LAYOUT-01: 同上，知识库名限 1 行
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Icon(MuseIcons.folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            },
            confirmText = stringResource(R.string.knowledge_import_target_confirm),
            onConfirm = {
                importTargetKbId = importTargetKbId.ifBlank { "default" }
                importTargetFolderPath =
                    KnowledgeFolderBrowser.importFolderPath(
                        targetKbId = importTargetKbId,
                        browsingKbId = browsingKbId,
                        currentFolderPath = currentFolderPath,
                        searchQuery = searchQuery,
                    )
                showImportTargetDialog = false
                continueImportAfterTargetChosen()
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { showImportTargetDialog = false },
        )
    }

    // 排序选择弹窗
    if (showSortMenu) {
        MuseDialog(
            onDismissRequest = { showSortMenu = false },
            title = stringResource(R.string.knowledge_sort),
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap),
                ) {
                    KnowledgeSortMode.entries.forEach { mode ->
                        val selected = mode == sortMode
                        Surface(
                            onClick = {
                                sortMode = mode
                                showSortMenu = false
                            },
                            shape = MuseShapes.semiLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        horizontal = MusePaddings.iconPadding,
                                        vertical = MusePaddings.inputPadding,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MusePaddings.iconPadding),
                            ) {
                                Icon(
                                    imageVector = mode.icon,
                                    contentDescription = null,
                                    tint = if (selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(MuseIconSizes.iconMedium),
                                )
                                Text(
                                    text = stringResource(mode.labelRes),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = MuseIcons.check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(MuseIconSizes.iconMedium),
                                    )
                                }
                            }
                        }
                    }
                }
            },
            dismissText = stringResource(R.string.common_cancel),
            onDismiss = { showSortMenu = false },
        )
    }

    // ── v2.4.6: 知识库生命周期(从管理页并入) ──

    // 新建知识库
    if (creatingKb) {
        KbEditDialog(
            title = stringResource(R.string.kb_manage_create),
            initialName = "",
            onConfirm = { name, desc ->
                if (name.isBlank()) {
                    MuseToast.show(context.getString(R.string.kb_manage_name_empty))
                } else {
                    scope.launch {
                        val now = System.currentTimeMillis()
                        kbDao.upsert(
                            io.zer0.muse.data.knowledge.KnowledgeBaseEntity(
                                id = "kb-$now",
                                name = name,
                                description = desc,
                                createdAt = now,
                                updatedAt = now,
                            ),
                        )
                        MuseToast.show(context.getString(R.string.kb_manage_created, name))
                    }
                    creatingKb = false
                }
            },
            onDismiss = { creatingKb = false },
        )
    }

    // 重命名 / 编辑知识库
    editingKb?.let { kb ->
        KbEditDialog(
            title = stringResource(R.string.common_edit),
            initialName = kb.name,
            options = KbEditOptions(initialDesc = kb.description),
            onConfirm = { name, desc ->
                if (name.isBlank()) {
                    MuseToast.show(context.getString(R.string.kb_manage_name_empty))
                } else {
                    scope.launch {
                        kbDao.upsert(kb.copy(name = name, description = desc, updatedAt = System.currentTimeMillis()))
                        MuseToast.show(context.getString(R.string.kb_manage_updated, name))
                    }
                    editingKb = null
                }
            },
            onDismiss = { editingKb = null },
        )
    }

    // 删除知识库
    deletingKb?.let { kb ->
        if (kb.id == "default") {
            MuseToast.show(context.getString(R.string.kb_manage_default_no_delete))
            deletingKb = null
        } else {
            ConfirmDeleteDialog(
                title = stringResource(R.string.common_delete),
                itemName = stringResource(R.string.kb_manage_delete_confirm, kb.name),
                onConfirm = {
                    val kbToDelete = kb
                    deletingKb = null
                    val opKey = "kb:${kbToDelete.id}"
                    if (opKey !in activeDeleteKeys) {
                        activeDeleteKeys = activeDeleteKeys + opKey
                        // 使用应用级长生命周期作用域，关闭弹窗或退出页面也不会中途打断删库事务
                        appScope.launch(kotlinx.coroutines.NonCancellable) {
                            try {
                                when (val result = cascade.deleteKnowledgeBase(kbToDelete.id)) {
                                    is io.zer0.common.Result.Success -> {
                                        val details = result.data
                                        Logger.i(
                                            "KnowledgeScreen",
                                            "删库 ${kbToDelete.id}: 文档 ${details.deletedDocs} 篇，" +
                                                "内部文档改挂 ${details.reassignedInternalDocs} 篇，" +
                                                "同步助手 ${details.detachedAssistants} 个",
                                        )
                                        withContext(Dispatchers.Main) {
                                            if (browsingKbId == kbToDelete.id) {
                                                browsingKbId = null
                                                currentFolderPath = ""
                                            }
                                            MuseToast.show(context.getString(R.string.kb_manage_deleted, kbToDelete.name))
                                        }
                                    }

                                    is io.zer0.common.Result.Error -> {
                                        Logger.w("KnowledgeScreen", "删库失败: ${kbToDelete.id}: ${result.message}", result.throwable)
                                        withContext(Dispatchers.Main) {
                                            MuseToast.show(
                                                context.getString(
                                                    R.string.knowledge_delete_failed_reason,
                                                    result.message.take(80).ifBlank { context.getString(R.string.common_load_failed) },
                                                ),
                                            )
                                        }
                                    }
                                }
                            } finally {
                                withContext(Dispatchers.Main) {
                                    activeDeleteKeys = activeDeleteKeys - opKey
                                }
                            }
                        }
                    }
                },
                onDismiss = { deletingKb = null },
            )
        }
    }

    // 重索引单库(二次确认)
    reindexConfirmKb?.let { kb ->
        MuseDialog(
            onDismissRequest = { reindexConfirmKb = null },
            title = stringResource(R.string.kb_reindex_all),
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.contentGap)) {
                    Text(
                        text = stringResource(R.string.kb_reindex_kb_confirm, kb.name, kb.docCount),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.kb_reindex_unavailable_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmText = stringResource(R.string.kb_reindex_all),
            destructive = true,
            onConfirm = {
                reindexConfirmKb = null
                kbReindexProgressPair = 0 to 0
                kbReindexDialogVisible = true
                scope.launch {
                    val ragConfig = runCatching { settings.getRagConfig() }.getOrElse { io.zer0.muse.rag.RagConfig() }
                    resultOf {
                        withContext(Dispatchers.IO) {
                            ragService.reindexAllInKbs(
                                kbIds = listOf(kb.id),
                                ragConfig = ragConfig,
                                onProgress = { done, total -> kbReindexProgressPair = done to total },
                            )
                        }
                    }.onSuccess { failures ->
                        kbReindexDialogVisible = false
                        if (failures.isEmpty()) {
                            MuseToast.show(context.getString(R.string.kb_reindex_done, kbReindexProgressPair.second))
                        } else {
                            MuseToast.show(
                                context.getString(R.string.kb_reindex_failed, failures.values.joinToString().take(120)),
                            )
                        }
                    }.onError { msg, _ ->
                        kbReindexDialogVisible = false
                        MuseToast.show(context.getString(R.string.knowledge_reindex_failed, msg.take(80)))
                    }
                }
            },
            onDismiss = { reindexConfirmKb = null },
        )
    }

    // 重索引进度对话框(KB 级)
    if (kbReindexDialogVisible) {
        val (done, total) = kbReindexProgressPair
        MuseDialog(
            onDismissRequest = { kbReindexDialogVisible = false },
            title = stringResource(R.string.kb_reindex_all),
            content = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    MuseSpinner(size = 28.dp)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = if (total > 0) "$done / $total" else stringResource(R.string.knowledge_reindexing_default),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            onConfirm = null,
            dismissText = null,
        )
    }

    // ── v2.4.6: 文件夹生命周期 ──

    // 新建文件夹
    if (creatingFolder) {
        val kbNow = browsingKbId
        KbEditDialog(
            title = stringResource(R.string.knowledge_folder_new),
            initialName = "",
            options = KbEditOptions(
                showDescription = false,
                nameLabel = stringResource(R.string.knowledge_folder_name_label),
            ),
            onConfirm = { name, _ ->
                if (kbNow == null || name.isBlank()) {
                    if (name.isBlank()) MuseToast.show(context.getString(R.string.knowledge_folder_name_empty))
                } else {
                    scope.launch {
                        val path = KnowledgeFolderBrowser.normalize(
                            if (currentFolderPath.isEmpty()) name else "$currentFolderPath/$name",
                        )
                        // 同层重名不静默 REPLACE:REPLACE 会把已有文件夹的 createdAt 洗掉,
                        // 也会把两个不同目录合并成一个,而用户以为新建了一个新的。
                        when (val result = cascade.createFolder(kbNow, path)) {
                            is io.zer0.muse.tools.KnowledgeCascade.FolderResult.Ok ->
                                MuseToast.show(context.getString(R.string.knowledge_folder_created, result.path))
                            io.zer0.muse.tools.KnowledgeCascade.FolderResult.NameConflict ->
                                MuseToast.show(
                                    context.getString(R.string.knowledge_folder_name_duplicate, path.substringAfterLast('/')),
                                )
                            io.zer0.muse.tools.KnowledgeCascade.FolderResult.NotFound ->
                                MuseToast.show(context.getString(R.string.knowledge_folder_name_empty))
                        }
                    }
                }
                creatingFolder = false
            },
            onDismiss = { creatingFolder = false },
        )
    }

    // 重命名文件夹(改路径末段)
    renamingFolder?.let { oldPath ->
        val kbNow = browsingKbId
        val oldName = oldPath.substringAfterLast('/')
        KbEditDialog(
            title = stringResource(R.string.knowledge_folder_rename),
            initialName = oldName,
            options = KbEditOptions(
                showDescription = false,
                nameLabel = stringResource(R.string.knowledge_folder_name_label),
            ),
            onConfirm = { newName, _ ->
                if (kbNow == null || newName.isBlank()) {
                    if (newName.isBlank()) MuseToast.show(context.getString(R.string.knowledge_folder_name_empty))
                } else {
                    renamingFolder = null
                    appScope.launch(kotlinx.coroutines.NonCancellable) {
                        // 文件夹行、文档 folderPath、助手文件夹作用域一起重写 ——
                        // 少改任何一边都会留下指向旧路径的失效绑定。
                        when (val result = cascade.renameFolder(kbNow, oldPath, newName)) {
                            is io.zer0.muse.tools.KnowledgeCascade.FolderResult.Ok -> {
                                withContext(Dispatchers.Main) {
                                    if (currentFolderPath == oldPath || currentFolderPath.startsWith("$oldPath/")) {
                                        currentFolderPath = result.path + currentFolderPath.removePrefix(oldPath)
                                    }
                                    MuseToast.show(context.getString(R.string.knowledge_folder_renamed, newName))
                                }
                            }
                            io.zer0.muse.tools.KnowledgeCascade.FolderResult.NameConflict ->
                                withContext(Dispatchers.Main) {
                                    MuseToast.show(context.getString(R.string.knowledge_folder_name_duplicate, newName))
                                }
                            io.zer0.muse.tools.KnowledgeCascade.FolderResult.NotFound ->
                                withContext(Dispatchers.Main) {
                                    MuseToast.show(context.getString(R.string.knowledge_folder_deleted))
                                }
                        }
                    }
                    return@KbEditDialog
                }
                renamingFolder = null
            },
            onDismiss = { renamingFolder = null },
        )
    }

    // 删除文件夹(含子目录;文档不删,目录信息清除后回到根)
    deletingFolder?.let { path ->
        val kbNow = browsingKbId
        ConfirmDeleteDialog(
            title = stringResource(R.string.knowledge_folder_delete),
            itemName = stringResource(R.string.knowledge_folder_delete_confirm, path),
            onConfirm = {
                deletingFolder = null
                if (kbNow != null) {
                    val opKey = "folder:$kbNow:$path"
                    if (opKey !in activeDeleteKeys) {
                        activeDeleteKeys = activeDeleteKeys + opKey
                        appScope.launch(kotlinx.coroutines.NonCancellable) {
                            try {
                                when (val result = cascade.deleteFolder(kbNow, path)) {
                                    is io.zer0.muse.tools.KnowledgeCascade.FolderResult.Ok -> {
                                        withContext(Dispatchers.Main) {
                                            if (currentFolderPath == path || currentFolderPath.startsWith("$path/")) {
                                                currentFolderPath = KnowledgeFolderBrowser.parent(path)
                                            }
                                            MuseToast.show(context.getString(R.string.knowledge_folder_deleted))
                                        }
                                    }
                                    io.zer0.muse.tools.KnowledgeCascade.FolderResult.NameConflict,
                                    io.zer0.muse.tools.KnowledgeCascade.FolderResult.NotFound,
                                    -> withContext(Dispatchers.Main) {
                                        MuseToast.show(context.getString(R.string.knowledge_folder_deleted))
                                    }
                                }
                            } finally {
                                withContext(Dispatchers.Main) {
                                    activeDeleteKeys = activeDeleteKeys - opKey
                                }
                            }
                        }
                    }
                }
            },
            onDismiss = { deletingFolder = null },
        )
    }
}
