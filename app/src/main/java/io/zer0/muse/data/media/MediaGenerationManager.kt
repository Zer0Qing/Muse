package io.zer0.muse.data.media

import android.content.Context
import io.zer0.ai.core.ProviderConfig
import io.zer0.ai.image.ImageGenParams
import io.zer0.ai.image.ImageService
import io.zer0.ai.video.VideoGenRequest
import io.zer0.ai.video.VideoGenerationService
import io.zer0.ai.video.VideoTaskReference
import io.zer0.common.AppJson
import io.zer0.common.Hashing
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.data.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Parameters captured for an image task submitted from Media Studio or Chat. */
@Serializable
data class StudioImageRequest(
    val prompt: String,
    val providerId: String,
    val modelId: String,
    val size: String = "1024x1024",
    val quality: String = "standard",
    val style: String = "",
    val n: Int = 1,
    val referenceImageUri: String? = null,
    val responseFormat: String = "url",
    val workflowRequestHash: String? = null,
)

/** Parameters captured for a video task submitted from Media Studio or Chat. */
@Serializable
data class StudioVideoRequest(
    val prompt: String,
    val providerId: String,
    val modelId: String,
    val duration: Int = 5,
    val resolution: String = "720p",
    val aspectRatio: String = "16:9",
    val referenceImageUri: String? = null,
    val remoteTask: VideoTaskReference? = null,
    val resultUrl: String? = null,
    val submissionPending: Boolean? = null,
    val requiresOriginalReferences: Boolean = false,
    val workflowRequestHash: String? = null,
)

internal data class WorkflowMediaOwner(val sessionId: String, val taskId: String) {
    fun mediaTaskId(kind: String): String =
        UUID.nameUUIDFromBytes("workflow-media\u0000$sessionId\u0000$taskId\u0000$kind".encodeToByteArray()).toString()
}

internal enum class MediaTaskRecovery {
    RETRY, QUERY_VIDEO, DOWNLOAD_VIDEO, DOWNLOAD_VIDEO_WITH_REFRESH, SUBMISSION_UNCERTAIN, REFERENCES_REQUIRED,
}

internal data class ToolVideoResult(
    val taskId: String,
    val localUri: String?,
    val resultUrl: String?,
    val status: String?,
    val recovery: MediaTaskRecovery?,
    val error: String?,
)

internal fun mediaTaskRecovery(task: MediaGenTaskEntity): MediaTaskRecovery {
    if (task.kind != MediaGenTaskEntity.KIND_VIDEO) return MediaTaskRecovery.RETRY
    val request = readVideoTaskRequest(task.paramsJson) ?: return MediaTaskRecovery.SUBMISSION_UNCERTAIN
    return when {
        request.resultUrl != null && request.remoteTask != null -> MediaTaskRecovery.DOWNLOAD_VIDEO_WITH_REFRESH
        request.resultUrl != null -> MediaTaskRecovery.DOWNLOAD_VIDEO
        request.remoteTask != null -> MediaTaskRecovery.QUERY_VIDEO
        request.submissionPending == false && (request.requiresOriginalReferences || task.referenceImagePath != null) &&
            task.referenceImagePath?.let { File(it).isFile && File(it).canRead() } != true -> MediaTaskRecovery.REFERENCES_REQUIRED
        request.submissionPending == false -> MediaTaskRecovery.RETRY
        else -> MediaTaskRecovery.SUBMISSION_UNCERTAIN
    }
}

private fun readVideoTaskRequest(paramsJson: String): StudioVideoRequest? =
    runCatching { AppJson.decodeFromString(StudioVideoRequest.serializer(), paramsJson) }
        .onFailure { Logger.w("MediaGenerationManager", "无法读取视频任务参数: ${it.javaClass.simpleName}") }
        .getOrNull()

internal fun isVideoSubmissionUncertain(task: MediaGenTaskEntity): Boolean =
    mediaTaskRecovery(task) == MediaTaskRecovery.SUBMISSION_UNCERTAIN

private fun remoteVideoUrl(source: String): String? =
    source.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }

internal fun canResumeWorkflowMedia(task: MediaGenTaskEntity): Boolean =
    task.kind == MediaGenTaskEntity.KIND_VIDEO && task.status in setOf(MediaGenTaskEntity.STATUS_FAILED, MediaGenTaskEntity.STATUS_CANCELLED) &&
        mediaTaskRecovery(task) in setOf(MediaTaskRecovery.QUERY_VIDEO, MediaTaskRecovery.DOWNLOAD_VIDEO, MediaTaskRecovery.DOWNLOAD_VIDEO_WITH_REFRESH)

private fun canContinueWorkflowMedia(task: MediaGenTaskEntity): Boolean = canResumeWorkflowMedia(task) ||
    (task.kind == MediaGenTaskEntity.KIND_VIDEO && task.status == MediaGenTaskEntity.STATUS_FAILED &&
        mediaTaskRecovery(task) in setOf(MediaTaskRecovery.RETRY, MediaTaskRecovery.REFERENCES_REQUIRED))

private fun workflowRequestHash(task: MediaGenTaskEntity): String? = when (task.kind) {
    MediaGenTaskEntity.KIND_IMAGE -> runCatching {
        AppJson.decodeFromString(StudioImageRequest.serializer(), task.paramsJson).workflowRequestHash
    }.onFailure { Logger.w("MediaGenerationManager", "Invalid workflow image state: ${it.javaClass.simpleName}") }.getOrNull()
    MediaGenTaskEntity.KIND_VIDEO -> readVideoTaskRequest(task.paramsJson)?.workflowRequestHash
    else -> null
}

private fun isWorkflowProviderMedia(source: String): Boolean = remoteVideoUrl(source) != null ||
    source.startsWith("data:image/", ignoreCase = true) || source.startsWith("data:video/", ignoreCase = true)

/**
 * Process-surviving coordinator for image and video generation tasks.
 *
 * Persists task lifecycle and downloaded local assets in Room so users can leave the screen,
 * cancel/retry tasks, browse the Gallery, and unify outputs from Studio, Chat Draw Mode, and LLM tools.
 */
class MediaGenerationManager(
    private val context: Context,
    private val dao: MediaGenDao,
    private val storage: MediaAssetStorage,
    private val settings: SettingsRepository,
    private val imageService: ImageService,
    private val videoGenerationService: VideoGenerationService,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val lifecycleMutex = Mutex()

    private val startupRecovery = scope.async {
        dao.markRunningTasksInterrupted(
            errorMessage = context.getString(R.string.media_studio_task_interrupted),
            updatedAt = System.currentTimeMillis(),
        )
    }

    fun observeTasks(): Flow<List<MediaGenTaskEntity>> = dao.observeAllTasks()

    fun observeActiveTasks(): Flow<List<MediaGenTaskEntity>> = dao.observeActiveTasks()

    fun observeAssets(): Flow<List<MediaGenAssetEntity>> = dao.observeAllAssets()

    fun observeAssetsPage(query: String, limit: Int): Flow<List<MediaGenAssetEntity>> =
        dao.observeAssetPage(query, limit)

    fun observeAsset(id: String): Flow<MediaGenAssetEntity?> = dao.observeAsset(id)

    fun observeTaskWithAssets(id: String): Flow<MediaTaskWithAssets?> = dao.observeTaskWithAssets(id)

    /** Enqueue and run a background image generation task; returns immediately with the new task ID. */
    suspend fun submitImageTask(request: StudioImageRequest, source: String = MediaGenTaskEntity.SOURCE_STUDIO): String {
        startupRecovery.await()
        val taskId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val cachedRefPath = request.referenceImageUri?.let { storage.persistReferenceImage(it, taskId) }
        val sanitizedRequest = request.copy(referenceImageUri = null)
        val task = MediaGenTaskEntity(
            id = taskId,
            kind = MediaGenTaskEntity.KIND_IMAGE,
            status = MediaGenTaskEntity.STATUS_RUNNING,
            prompt = request.prompt,
            providerId = request.providerId,
            modelId = request.modelId,
            paramsJson = AppJson.encodeToString(StudioImageRequest.serializer(), sanitizedRequest),
            referenceImagePath = cachedRefPath,
            elapsedSeconds = 0,
            errorMessage = null,
            source = source,
            createdAt = now,
            updatedAt = now,
        )
        dao.upsertTask(task)

        val job = scope.launch(start = CoroutineStart.LAZY) {
            runImageJob(taskId, request, cachedRefPath)
        }
        activeJobs[taskId] = job
        job.start()
        return taskId
    }

    /** Enqueue and run a background video generation task; returns immediately with the new task ID. */
    suspend fun submitVideoTask(request: StudioVideoRequest, source: String = MediaGenTaskEntity.SOURCE_STUDIO): String {
        startupRecovery.await()
        val taskId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val cachedRefPath = request.referenceImageUri?.let { storage.persistReferenceImage(it, taskId) }
        val sanitizedRequest = request.copy(referenceImageUri = null, submissionPending = false,
            requiresOriginalReferences = request.requiresOriginalReferences || request.referenceImageUri != null)
        val task = MediaGenTaskEntity(
            id = taskId,
            kind = MediaGenTaskEntity.KIND_VIDEO,
            status = MediaGenTaskEntity.STATUS_RUNNING,
            prompt = request.prompt,
            providerId = request.providerId,
            modelId = request.modelId,
            paramsJson = AppJson.encodeToString(StudioVideoRequest.serializer(), sanitizedRequest),
            referenceImagePath = cachedRefPath,
            elapsedSeconds = 0,
            errorMessage = null,
            source = source,
            createdAt = now,
            updatedAt = now,
        )
        dao.upsertTask(task)

        val job = scope.launch(start = CoroutineStart.LAZY) {
            runVideoJob(taskId, request, cachedRefPath)
        }
        activeJobs[taskId] = job
        job.start()
        return taskId
    }

    /**
     * Record and locally cache images generated externally (e.g. Chat Draw Mode or LLM `generate_image`).
     * Returns `file://` URIs for persisted files, falling back to original sources on storage failure.
     */
    suspend fun recordExternalImageResult(
        prompt: String,
        providerId: String,
        modelId: String,
        rawSources: List<String>,
        paramsJson: String = "{}",
        source: String = MediaGenTaskEntity.SOURCE_CHAT,
    ): List<String> {
        if (rawSources.isEmpty()) return emptyList()
        val taskId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        dao.upsertTask(
            MediaGenTaskEntity(
                id = taskId,
                kind = MediaGenTaskEntity.KIND_IMAGE,
                status = MediaGenTaskEntity.STATUS_SUCCEEDED,
                prompt = prompt,
                providerId = providerId,
                modelId = modelId,
                paramsJson = paramsJson,
                source = source,
                createdAt = now,
                updatedAt = now,
            ),
        )
        val assets = mutableListOf<MediaGenAssetEntity>()
        val resolvedUris = rawSources.map { raw ->
            val assetId = UUID.randomUUID().toString()
            val stored = storage.persistImage(raw, assetId)
            if (stored != null) {
                assets.add(
                    MediaGenAssetEntity(
                        id = assetId,
                        taskId = taskId,
                        kind = MediaGenTaskEntity.KIND_IMAGE,
                        localPath = stored.localPath,
                        remoteUrl = stored.remoteUrl,
                        mimeType = stored.mimeType,
                        width = stored.width,
                        height = stored.height,
                        prompt = prompt,
                        modelId = modelId,
                        providerId = providerId,
                        paramsJson = paramsJson,
                        createdAt = now,
                    ),
                )
                "file://${stored.localPath}"
            } else {
                raw
            }
        }
        if (assets.isNotEmpty()) {
            dao.insertAssets(assets)
        }
        return resolvedUris
    }

    /**
     * Record and locally cache a video generated externally (e.g. LLM `generate_video`).
     * Returns `file://` URI for the downloaded local file, falling back to [rawSource] on failure.
     */
    suspend fun recordExternalVideoResult(
        prompt: String,
        providerId: String,
        modelId: String,
        rawSource: String,
        paramsJson: String = "{}",
        source: String = MediaGenTaskEntity.SOURCE_TOOL,
    ): String {
        val request = StudioVideoRequest(
            prompt = prompt,
            providerId = providerId,
            modelId = modelId,
            resultUrl = rawSource,
            submissionPending = false,
        )
        return runInlineVideoJob(request, source, assetParamsJson = paramsJson).localUri ?: rawSource
    }

    internal suspend fun generateToolVideo(provider: ProviderConfig, request: VideoGenRequest): ToolVideoResult {
        val task = StudioVideoRequest(
            prompt = request.prompt,
            providerId = provider.id,
            modelId = request.model,
            duration = request.duration,
            resolution = request.resolution,
            aspectRatio = request.aspectRatio,
            submissionPending = false,
            requiresOriginalReferences = request.referenceImages.isNotEmpty(),
        )
        return runInlineVideoJob(task, MediaGenTaskEntity.SOURCE_TOOL, provider, request)
    }

    internal suspend fun generateWorkflowImage(
        owner: WorkflowMediaOwner,
        request: StudioImageRequest,
        canExecute: suspend () -> Boolean,
    ): MediaTaskWithAssets? {
        val serializer = StudioImageRequest.serializer()
        val hash = Hashing.sha256Hex(AppJson.encodeToString(serializer, request.copy(workflowRequestHash = null)))
        val persisted = request.copy(referenceImageUri = null, workflowRequestHash = hash)
        val task = workflowMediaTask(owner, MediaGenTaskEntity.KIND_IMAGE, request.prompt, request.providerId, request.modelId,
            AppJson.encodeToString(serializer, persisted))
        return runWorkflowMedia(task, hash, canExecute) {
            runImageJob(task.id, request, cachedRefPath = null, workflowPermit = canExecute)
        }
    }

    internal suspend fun generateWorkflowVideo(
        owner: WorkflowMediaOwner,
        provider: ProviderConfig,
        request: VideoGenRequest,
        canExecute: suspend () -> Boolean,
    ): MediaTaskWithAssets? {
        val parameters = listOf(
            provider.id, request.model, request.prompt, request.duration.toString(), request.resolution, request.aspectRatio,
            request.width.toString(), request.height.toString(), request.frameRate.toString(), request.numFrames.toString(),
            request.negativePrompt, request.baseUrl.orEmpty(), request.videoGenerationsPath.orEmpty(),
        ) + request.referenceImages
        val hash = Hashing.sha256Hex(AppJson.encodeToString(ListSerializer(String.serializer()), parameters))
        val persisted = StudioVideoRequest(
            prompt = request.prompt, providerId = provider.id, modelId = request.model, duration = request.duration,
            resolution = request.resolution, aspectRatio = request.aspectRatio, submissionPending = false,
            requiresOriginalReferences = request.referenceImages.isNotEmpty(), workflowRequestHash = hash,
        )
        val task = workflowMediaTask(owner, MediaGenTaskEntity.KIND_VIDEO, request.prompt, provider.id, request.model,
            AppJson.encodeToString(StudioVideoRequest.serializer(), persisted))
        return runWorkflowMedia(task, hash, canExecute) { existing ->
            val video = existing?.let { requireNotNull(readVideoTaskRequest(it.paramsJson)) } ?: persisted
            runVideoJob(task.id, video, cachedRefPath = null, selectedProvider = provider, submission = request, workflowPermit = canExecute)
        }
    }

    private fun workflowMediaTask(
        owner: WorkflowMediaOwner, kind: String, prompt: String, providerId: String, modelId: String, paramsJson: String,
    ): MediaGenTaskEntity {
        val now = System.currentTimeMillis()
        return MediaGenTaskEntity(
            owner.mediaTaskId(kind), kind, MediaGenTaskEntity.STATUS_RUNNING, prompt, providerId, modelId, paramsJson,
            source = MediaGenTaskEntity.SOURCE_WORKFLOW, createdAt = now, updatedAt = now,
        )
    }

    private suspend fun runWorkflowMedia(
        task: MediaGenTaskEntity,
        requestHash: String,
        canExecute: suspend () -> Boolean,
        generate: suspend (MediaGenTaskEntity?) -> Unit,
    ): MediaTaskWithAssets? = supervisorScope {
        startupRecovery.await()
        val job = lifecycleMutex.withLock {
            if (!canExecute()) return@supervisorScope null
            val existing = dao.getTaskById(task.id)
            if (existing != null && (existing.source != task.source || existing.kind != task.kind || workflowRequestHash(existing) != requestHash)) {
                return@supervisorScope null
            }
            activeJobs[task.id]?.let { return@withLock it }
            if (existing != null && !canContinueWorkflowMedia(existing)) return@withLock null
            val child = launch(start = CoroutineStart.LAZY) { generate(existing) }
            try {
                withContext(NonCancellable) {
                    if (existing == null) dao.upsertTask(task)
                    else dao.updateTaskStatus(task.id, MediaGenTaskEntity.STATUS_RUNNING, null, System.currentTimeMillis())
                    activeJobs[task.id] = child
                    if (!child.start()) {
                        activeJobs.remove(task.id, child)
                        dao.finishRunningTask(task.id, MediaGenTaskEntity.STATUS_CANCELLED, null, System.currentTimeMillis())
                    }
                }
                child
            } catch (error: Exception) {
                child.cancel()
                activeJobs.remove(task.id, child)
                throw error
            }
        }
        job?.join()
        val saved = dao.getTaskWithAssets(task.id) ?: return@supervisorScope null
        saved.takeIf { it.task.source == task.source && workflowRequestHash(it.task) == requestHash }
    }

    internal suspend fun readWorkflowAsset(asset: MediaGenAssetEntity, maxBytes: Int): ReviewedMediaBytes? =
        storage.readReviewedMedia(asset, maxBytes)

    private suspend fun runInlineVideoJob(
        request: StudioVideoRequest,
        source: String,
        provider: ProviderConfig? = null,
        submission: VideoGenRequest? = null,
        assetParamsJson: String? = null,
    ): ToolVideoResult = supervisorScope {
        startupRecovery.await()
        val taskId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val job = async(start = CoroutineStart.LAZY) {
            runVideoJob(
                taskId, request, cachedRefPath = null, assetParamsJson = assetParamsJson,
                selectedProvider = provider, submission = submission,
            )
        }
        val localUri = try {
            lifecycleMutex.withLock {
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    activeJobs[taskId] = job
                    val url = request.resultUrl?.let(::remoteVideoUrl)
                    val persisted = request.copy(
                        resultUrl = url,
                        submissionPending = if (request.resultUrl != null && url == null) null else request.submissionPending,
                    )
                    dao.upsertTask(
                        MediaGenTaskEntity(
                            id = taskId,
                            kind = MediaGenTaskEntity.KIND_VIDEO,
                            status = MediaGenTaskEntity.STATUS_RUNNING,
                            prompt = request.prompt,
                            providerId = request.providerId,
                            modelId = request.modelId,
                            paramsJson = AppJson.encodeToString(StudioVideoRequest.serializer(), persisted),
                            source = source,
                            createdAt = now,
                            updatedAt = now,
                        ),
                    )
                    if (!job.start()) {
                        dao.finishRunningTask(taskId, MediaGenTaskEntity.STATUS_CANCELLED, null, System.currentTimeMillis())
                    }
                }
            }
            job.await()
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            job.cancel()
            withContext(NonCancellable) { job.join() }
            activeJobs.remove(taskId, job)
        }
        val task = dao.getTaskById(taskId)
        ToolVideoResult(
            taskId = taskId,
            localUri = localUri,
            resultUrl = task?.let { readVideoTaskRequest(it.paramsJson)?.resultUrl },
            status = task?.status,
            recovery = task?.let(::mediaTaskRecovery),
            error = task?.errorMessage,
        )
    }

    fun cancelTask(taskId: String) {
        val job = activeJobs[taskId] ?: return
        scope.launch {
            lifecycleMutex.withLock {
                if (activeJobs[taskId] === job) {
                    dao.finishRunningTask(taskId, MediaGenTaskEntity.STATUS_CANCELLED, null, System.currentTimeMillis())
                    job.cancel()
                }
            }
        }
    }

    suspend fun retryTask(taskId: String, refreshVideoLink: Boolean = false): String? = lifecycleMutex.withLock {
        startupRecovery.await()
        val prev = dao.getTaskById(taskId) ?: return@withLock null
        if (prev.status != MediaGenTaskEntity.STATUS_FAILED && prev.status != MediaGenTaskEntity.STATUS_CANCELLED) {
            return@withLock null
        }
        val recovery = mediaTaskRecovery(prev)
        if (recovery == MediaTaskRecovery.SUBMISSION_UNCERTAIN || recovery == MediaTaskRecovery.REFERENCES_REQUIRED ||
            (prev.source == MediaGenTaskEntity.SOURCE_WORKFLOW && !canResumeWorkflowMedia(prev)) ||
            (refreshVideoLink && recovery != MediaTaskRecovery.DOWNLOAD_VIDEO_WITH_REFRESH)
        ) {
            return@withLock null
        }
        when (prev.kind) {
            MediaGenTaskEntity.KIND_IMAGE -> {
                val refDataUri = prev.referenceImagePath?.let { storage.readFileAsDataUri(it) }
                val parsed = runCatching {
                    AppJson.decodeFromString(StudioImageRequest.serializer(), prev.paramsJson)
                }.getOrDefault(
                    StudioImageRequest(
                        prompt = prev.prompt,
                        providerId = prev.providerId,
                        modelId = prev.modelId,
                    ),
                )
                submitImageTask(parsed.copy(referenceImageUri = refDataUri), source = prev.source)
            }
            MediaGenTaskEntity.KIND_VIDEO -> {
                val parsed = runCatching {
                    AppJson.decodeFromString(StudioVideoRequest.serializer(), prev.paramsJson)
                }.getOrDefault(
                    StudioVideoRequest(
                        prompt = prev.prompt,
                        providerId = prev.providerId,
                        modelId = prev.modelId,
                    ),
                )
                if (parsed.remoteTask != null || parsed.resultUrl != null) {
                    val request = if (refreshVideoLink) parsed.copy(resultUrl = null) else parsed
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        runVideoJob(taskId, request, prev.referenceImagePath)
                    }
                    if (activeJobs.putIfAbsent(taskId, job) != null) {
                        job.cancel()
                        return@withLock null
                    }
                    try {
                        dao.updateTaskStatus(taskId, MediaGenTaskEntity.STATUS_RUNNING, null, System.currentTimeMillis())
                        job.start()
                    } catch (error: Exception) {
                        activeJobs.remove(taskId, job)
                        job.cancel()
                        throw error
                    }
                    taskId
                } else {
                    val refDataUri = prev.referenceImagePath?.let { storage.readFileAsDataUri(it) }
                    if ((parsed.requiresOriginalReferences || prev.referenceImagePath != null) && refDataUri == null) return@withLock null
                    submitVideoTask(parsed.copy(referenceImageUri = refDataUri), source = prev.source)
                }
            }
            else -> null
        }
    }

    suspend fun deleteTask(taskId: String) {
        lifecycleMutex.withLock {
            activeJobs.remove(taskId)?.cancel()
            val task = dao.getTaskById(taskId)
            if (task?.source == MediaGenTaskEntity.SOURCE_WORKFLOW) {
                // Preserve the submission identity after the user dismisses the Studio entry.
                dao.updateTaskStatus(taskId, MediaGenTaskEntity.STATUS_DISMISSED, null, System.currentTimeMillis())
            } else {
                dao.deleteTask(taskId)
            }
        }
    }

    suspend fun toggleFavorite(assetId: String) {
        val asset = dao.getAssetById(assetId) ?: return
        dao.setAssetFavorite(assetId, !asset.favorite)
    }

    suspend fun deleteAsset(assetId: String) {
        val asset = dao.getAssetById(assetId) ?: return
        storage.deleteFilesFor(asset)
        dao.deleteAsset(assetId)
    }

    private suspend fun runImageJob(
        taskId: String,
        request: StudioImageRequest,
        cachedRefPath: String?,
        workflowPermit: (suspend () -> Boolean)? = null,
    ) {
        val assets = mutableListOf<MediaGenAssetEntity>()
        var committed = false
        try {
            val provider = if (request.providerId.isBlank()) settings.get() else settings.getProviderById(request.providerId)
            val route = when (val resolution = MediaGenerationRouting.resolveImage(
                providers = listOfNotNull(provider),
                activeProviderId = provider?.id,
                providerId = request.providerId,
                modelId = request.modelId,
            )) {
                is MediaGenerationRoute.Ready -> resolution
                is MediaGenerationRoute.Unavailable -> error(context.getString(resolution.issue.messageRes))
            }
            val refInput = request.referenceImageUri
                ?: cachedRefPath?.let { storage.readFileAsDataUri(it) }
            val effectiveModel = route.modelId.ifBlank { imageService.defaultModelFor(route.provider).orEmpty() }
            val params = ImageGenParams(
                model = effectiveModel,
                size = request.size,
                quality = request.quality,
                style = request.style,
                responseFormat = request.responseFormat,
                n = request.n.coerceAtLeast(1),
                referenceImageUri = refInput,
            )
            if (workflowPermit?.invoke() == false) throw CancellationException("Workflow image access withdrawn")
            val urls = imageService.generate(request.prompt, params, route.provider)
            if (urls.isEmpty()) error(context.getString(R.string.err_image_gen_no_result))

            val now = System.currentTimeMillis()
            for (raw in urls) {
                if (workflowPermit?.invoke() == false) throw CancellationException("Workflow image access withdrawn")
                if (workflowPermit != null && !isWorkflowProviderMedia(raw)) continue
                val assetId = UUID.randomUUID().toString()
                val stored = storage.persistImage(raw, assetId) ?: continue
                assets += MediaGenAssetEntity(
                    id = assetId,
                    taskId = taskId,
                    kind = MediaGenTaskEntity.KIND_IMAGE,
                    localPath = stored.localPath,
                    remoteUrl = stored.remoteUrl,
                    mimeType = stored.mimeType,
                    width = stored.width,
                    height = stored.height,
                    prompt = request.prompt,
                    modelId = effectiveModel,
                    providerId = route.provider.id,
                    paramsJson = AppJson.encodeToString(
                        StudioImageRequest.serializer(),
                        request.copy(providerId = route.provider.id, modelId = effectiveModel, referenceImageUri = null),
                    ),
                    createdAt = now,
                )
            }
            if (assets.isEmpty()) error(context.getString(R.string.err_image_gen_no_result))
            if (workflowPermit?.invoke() == false) throw CancellationException("Workflow image access withdrawn")
            withContext(NonCancellable) {
                committed = dao.finishRunningTaskWithAssets(taskId, assets, now)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                dao.finishRunningTask(taskId, MediaGenTaskEntity.STATUS_CANCELLED, null, System.currentTimeMillis())
            }
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "runImageJob failed taskId=$taskId: ${e.message}")
            dao.finishRunningTask(
                id = taskId,
                status = MediaGenTaskEntity.STATUS_FAILED,
                errorMessage = e.message ?: context.getString(R.string.err_chat_unknown),
                updatedAt = System.currentTimeMillis(),
            )
        } finally {
            if (!committed) assets.forEach(storage::deleteFilesFor)
            activeJobs.remove(taskId)
        }
    }

    private suspend fun runVideoJob(
        taskId: String,
        request: StudioVideoRequest,
        cachedRefPath: String?,
        assetParamsJson: String? = null,
        selectedProvider: ProviderConfig? = null,
        submission: VideoGenRequest? = null,
        workflowPermit: (suspend () -> Boolean)? = null,
    ): String? {
        var persistedRequest = request.copy(referenceImageUri = null, resultUrl = request.resultUrl?.let(::remoteVideoUrl))
        try {
            val provider = if (request.resultUrl == null) {
                selectedProvider ?: settings.getProviderById(request.providerId)
                    ?: error(context.getString(R.string.media_studio_no_video_provider))
            } else {
                null
            }
            val refInput = if (request.resultUrl == null && request.remoteTask == null) {
                request.referenceImageUri ?: cachedRefPath?.let { storage.readFileAsDataUri(it) }
            } else {
                null
            }
            val videoReq = submission ?: VideoGenRequest(
                prompt = request.prompt,
                model = request.modelId,
                duration = request.duration,
                resolution = request.resolution,
                aspectRatio = request.aspectRatio,
                referenceImages = listOfNotNull(refInput?.takeIf { it.isNotBlank() }),
            )
            val onProgress: (Long) -> Unit = { elapsedSec ->
                    scope.launch {
                        dao.updateTaskProgress(taskId, elapsedSec.toInt(), System.currentTimeMillis())
                    }
                }
            if (workflowPermit?.invoke() == false) throw CancellationException("Workflow video access withdrawn")
            val videoUrl = request.resultUrl ?: if (request.remoteTask != null) {
                videoGenerationService.resumeVideo(requireNotNull(provider), videoReq, request.remoteTask, onProgress).getOrThrow()
            } else {
                persistedRequest = persistedRequest.copy(submissionPending = true)
                check(dao.updateRunningTaskParams(taskId, AppJson.encodeToString(StudioVideoRequest.serializer(), persistedRequest), System.currentTimeMillis()) == 1) {
                    "视频任务已取消或删除"
                }
                videoGenerationService.generateVideo(
                    providerConfig = requireNotNull(provider),
                    request = videoReq,
                    onProgress = onProgress,
                    onSubmitted = { reference ->
                        persistedRequest = persistedRequest.copy(remoteTask = reference, submissionPending = false)
                        saveVideoCheckpoint(taskId, persistedRequest)
                    },
                ).getOrThrow()
            }
            check(request.workflowRequestHash == null || isWorkflowProviderMedia(videoUrl)) { "Video provider did not return external media" }
            val downloadUrl = remoteVideoUrl(videoUrl)
            persistedRequest = persistedRequest.copy(
                resultUrl = downloadUrl,
                submissionPending = if (downloadUrl != null || persistedRequest.remoteTask != null) false else null,
            )
            saveVideoCheckpoint(taskId, persistedRequest)
            if (workflowPermit?.invoke() == false) throw CancellationException("Workflow video access withdrawn")

            val now = System.currentTimeMillis()
            val assetId = UUID.randomUUID().toString()
            val stored = storage.persistVideo(videoUrl, assetId)
                ?: error(context.getString(R.string.media_studio_video_save_failed))
            val asset = MediaGenAssetEntity(
                id = assetId,
                taskId = taskId,
                kind = MediaGenTaskEntity.KIND_VIDEO,
                localPath = stored.localPath,
                thumbnailPath = stored.thumbnailPath,
                remoteUrl = stored.remoteUrl ?: downloadUrl,
                mimeType = stored.mimeType,
                width = stored.width,
                height = stored.height,
                durationMs = stored.durationMs,
                prompt = request.prompt,
                modelId = request.modelId,
                providerId = request.providerId,
                paramsJson = assetParamsJson
                    ?: AppJson.encodeToString(
                        StudioVideoRequest.serializer(),
                        request.copy(referenceImageUri = null, remoteTask = null, resultUrl = null, submissionPending = null),
                    ),
                createdAt = now,
            )
            if (!dao.finishRunningTaskWithAssets(taskId, listOf(asset), now)) {
                storage.deleteFilesFor(asset)
                return null
            }
            return "file://${stored.localPath}"
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                dao.finishRunningTask(taskId, MediaGenTaskEntity.STATUS_CANCELLED, null, System.currentTimeMillis())
            }
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "runVideoJob failed taskId=$taskId: ${e.message}")
            dao.finishRunningTask(
                id = taskId,
                status = MediaGenTaskEntity.STATUS_FAILED,
                errorMessage = if (persistedRequest.submissionPending == true && persistedRequest.remoteTask == null) {
                    context.getString(R.string.media_studio_submission_unknown)
                } else {
                    e.message ?: context.getString(R.string.err_chat_unknown)
                },
                updatedAt = System.currentTimeMillis(),
            )
            return null
        } finally {
            activeJobs.remove(taskId)
        }
    }

    private suspend fun saveVideoCheckpoint(taskId: String, request: StudioVideoRequest) {
        withContext(NonCancellable) {
            val payload = AppJson.encodeToString(StudioVideoRequest.serializer(), request)
            check(dao.checkpointVideoTask(taskId, payload, System.currentTimeMillis()) == 1) { "视频任务已删除" }
        }
        currentCoroutineContext().ensureActive()
    }

    companion object {
        private const val TAG = "MediaGenerationManager"
    }
}
