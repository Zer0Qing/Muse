package io.zer0.muse.web.a2a

import kotlinx.serialization.Serializable

internal const val PHONE_TASK_EXTENSION = "https://museai.ltd/a2a/extensions/phone-tasks/v1"
internal const val PHONE_TASK_ID_PREFIX = "phone-"

@Serializable
internal enum class PhoneTaskState {
    PENDING, LAUNCHING, LAUNCH_REQUESTED, RESULT_SHARED, WORKFLOW_STARTING, WORKFLOW_STARTED, WORKFLOW_START_FAILED,
    DENIED, CANCELED, EXPIRED, LAUNCH_FAILED, INTERRUPTED,
}

internal sealed interface PhoneTaskAction {
    data class OpenApp(val packageName: String) : PhoneTaskAction
    data class ShareResult(val request: WorkflowResultRequest) : PhoneTaskAction
    data class RunWorkflow(val routineId: String, val input: String) : PhoneTaskAction
}

internal enum class PhoneTaskAccess { APP_LAUNCH, WORKFLOW_RESULT, WORKFLOW_RUN }

@Serializable
internal data class PhoneRoutineRequest(val routineId: String, val inputHash: String, val protectedInput: String)

@Serializable
internal data class A2aPhoneTask(
    val id: String,
    val owner: String,
    val grant: String,
    val packageName: String,
    val createdAt: Long,
    val approvalDeadline: Long,
    val updatedAt: Long = createdAt,
    val state: PhoneTaskState = PhoneTaskState.PENDING,
    val worker: String = "",
    val shareRequest: WorkflowResultRequest? = null,
    val protectedResult: String = "",
    val routineRequest: PhoneRoutineRequest? = null,
    val resultFileId: String = "",
) {
    val access: PhoneTaskAccess get() = when {
        routineRequest != null -> PhoneTaskAccess.WORKFLOW_RUN
        shareRequest != null -> PhoneTaskAccess.WORKFLOW_RESULT
        else -> PhoneTaskAccess.APP_LAUNCH
    }
    val mayHaveWorkflowRun: Boolean get() = state == PhoneTaskState.WORKFLOW_STARTING || state == PhoneTaskState.WORKFLOW_STARTED

    fun visibleAt(now: Long, connection: A2aConnection?, workerId: String?): A2aPhoneTask = when (state) {
        PhoneTaskState.PENDING -> when {
            connection?.grantFor(access) != grant -> copy(state = PhoneTaskState.CANCELED)
            approvalDeadline <= now -> copy(state = PhoneTaskState.EXPIRED, updatedAt = approvalDeadline)
            else -> this
        }
        PhoneTaskState.LAUNCHING -> if (worker == workerId) this else copy(state = PhoneTaskState.INTERRUPTED)
        PhoneTaskState.WORKFLOW_STARTING -> if (worker == workerId) this else copy(state = PhoneTaskState.WORKFLOW_START_FAILED)
        PhoneTaskState.LAUNCH_REQUESTED, PhoneTaskState.RESULT_SHARED, PhoneTaskState.WORKFLOW_STARTED,
        PhoneTaskState.WORKFLOW_START_FAILED, PhoneTaskState.DENIED, PhoneTaskState.CANCELED,
        PhoneTaskState.EXPIRED, PhoneTaskState.LAUNCH_FAILED, PhoneTaskState.INTERRUPTED,
        -> this
    }

    fun toTask(sharedResult: SharedWorkflowResult? = null): A2aTask {
        val status = when (state) {
            PhoneTaskState.PENDING -> A2aTaskState.AUTH_REQUIRED
            PhoneTaskState.LAUNCHING, PhoneTaskState.WORKFLOW_STARTING -> A2aTaskState.WORKING
            PhoneTaskState.LAUNCH_REQUESTED, PhoneTaskState.RESULT_SHARED -> A2aTaskState.COMPLETED
            PhoneTaskState.DENIED -> A2aTaskState.REJECTED
            PhoneTaskState.CANCELED -> A2aTaskState.CANCELED
            PhoneTaskState.EXPIRED, PhoneTaskState.LAUNCH_FAILED, PhoneTaskState.INTERRUPTED,
            PhoneTaskState.WORKFLOW_START_FAILED, PhoneTaskState.WORKFLOW_STARTED -> A2aTaskState.FAILED
        }
        val detail = when (state) {
            PhoneTaskState.PENDING -> "Review the request in Muse on the phone."
            PhoneTaskState.EXPIRED -> "Phone approval expired."
            PhoneTaskState.LAUNCH_FAILED -> "Android did not accept the launch request."
            PhoneTaskState.INTERRUPTED -> "The launch result is unknown. Check the phone before sending another request."
            PhoneTaskState.WORKFLOW_STARTED, PhoneTaskState.WORKFLOW_START_FAILED ->
                "The workflow run is unavailable. Check the phone before sending another request."
            PhoneTaskState.RESULT_SHARED -> "The shared result is unavailable.".takeIf { protectedResult.isBlank() && resultFileId.isBlank() }
            PhoneTaskState.DENIED, PhoneTaskState.CANCELED, PhoneTaskState.LAUNCHING, PhoneTaskState.LAUNCH_REQUESTED,
            PhoneTaskState.WORKFLOW_STARTING -> null
        }
        val artifacts = when (state) {
            PhoneTaskState.LAUNCH_REQUESTED ->
                listOf(A2aArtifact(name = "launch result", parts = listOf(A2aPart(text = "Launch requested from Android."))))
            PhoneTaskState.RESULT_SHARED -> listOfNotNull(sharedResult?.toArtifact())
            else -> emptyList()
        }
        return A2aTask(id = id, contextId = id, state = status, artifacts = artifacts, error = detail)
    }
}
