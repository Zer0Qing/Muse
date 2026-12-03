package io.zer0.muse.data.agentbot

import io.zer0.muse.data.skill.SCOPED_SKILL_ID_PREFIX
import io.zer0.muse.data.skill.SkillEntity
import io.zer0.muse.data.skill.SkillOwner
import io.zer0.muse.data.skill.SkillRepository
import io.zer0.muse.tools.SkillImporter

internal const val ROUTINE_TASK_PREFIX = "routine-task:"

internal fun parseRoutineTaskLink(value: String): Pair<String, Long>? {
    if (!value.startsWith(ROUTINE_TASK_PREFIX)) return null
    val payload = value.removePrefix(ROUTINE_TASK_PREFIX)
    val timestampSeparator = payload.lastIndexOf(':')
    if (timestampSeparator <= 0) return null
    val runAt = payload.substring(timestampSeparator + 1).toLongOrNull() ?: return null
    return payload.substring(0, timestampSeparator) to runAt
}

internal val BotTaskEntity.hasScopedRoutineSkill: Boolean
    get() = scopedSkillSpaceId.isNotBlank() || isScopedRoutineTaskLink(requestMessageId)

internal fun isScopedRoutineTaskLink(requestMessageId: String): Boolean =
    requestMessageId.startsWith(ROUTINE_TASK_PREFIX + SCOPED_SKILL_ID_PREFIX)

internal suspend fun resolveScopedRoutineSkill(
    task: BotTaskEntity,
    repository: AgentBotRepository,
    skills: SkillRepository?,
): SkillEntity? {
    val spaceId = task.scopedSkillSpaceId
    if (spaceId.isBlank() || task.botId.isBlank()) return null
    val routineId = parseRoutineTaskLink(task.requestMessageId)?.first ?: return null
    val routine = repository.getRoutine(routineId) ?: return null
    if (!routine.enabled || routine.botId != task.botId || routine.ownerSpaceId != spaceId ||
        routine.triggerType != RoutineTriggerType.MANUAL || routine.runStepByStep || routine.skillId != routineId ||
        !routineId.startsWith(SCOPED_SKILL_ID_PREFIX)
    ) return null
    if (!repository.canUseLocalRoutineSession(task.botId, task.originSessionId)) return null
    val skill = skills?.getOwned(SkillOwner(task.botId, spaceId), routineId) ?: return null
    return skill.takeIf { it.enabled && SkillImporter.decodePromptText(it.implementationKotlin)?.isNotBlank() == true }
}
