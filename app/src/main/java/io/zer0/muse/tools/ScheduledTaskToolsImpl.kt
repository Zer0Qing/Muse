package io.zer0.muse.tools

import android.content.Context
import androidx.room.withTransaction
import io.zer0.common.Result
import io.zer0.common.resultOf
import io.zer0.muse.data.schedule.AutomationConfig.Action
import io.zer0.muse.data.schedule.AutomationConfig.toCondition
import io.zer0.muse.data.schedule.AutomationConfig.toJson
import io.zer0.muse.data.schedule.SCHEDULED_TASK_IN_PROGRESS
import io.zer0.muse.data.schedule.ScheduledTaskNoticeStatus
import io.zer0.muse.data.schedule.ScheduledTaskEntity
import io.zer0.muse.data.schedule.ScheduledTaskExecutionEntity
import io.zer0.muse.data.schedule.decodeScheduledAction
import io.zer0.muse.data.schedule.parseScheduledToolParameters
import io.zer0.muse.data.schedule.readScheduledActionConfig
import io.zer0.muse.data.schedule.scheduledNoticeStatus
import io.zer0.muse.data.session.MuseDb
import io.zer0.muse.schedule.ScheduledTaskRunner
import io.zer0.muse.ui.theme.MuseDateFormats
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import java.util.Date
import java.util.UUID

/**
 * P1-3b 拆域：定时任务工具实现（从 ToolRegistry.kt 原样迁移）。
 * 由 ScheduledTaskToolsRegistrar 注册到 ToolRegistry。
 */
class ScheduledTaskToolsImpl(private val context: Context) {
    private val fmtDateTimeMin = ThreadLocal.withInitial { MuseDateFormats.dateTimeShort() }

    // ── v1.0.17: 定时任务工具 ──────────────────────────────────────────

    /** 格式化时间戳为可读字符串(<=0 视为已禁用)。 */
    fun formatTimestamp(ts: Long): String {
        return when {
            ts == SCHEDULED_TASK_IN_PROGRESS -> "正在执行"
            ts > 0 -> fmtDateTimeMin.get()?.format(Date(ts)) ?: "未知"
            else -> "已禁用"
        }
    }

    /** 格式化定时任务为单条摘要。 */
    fun formatScheduledTask(t: ScheduledTaskEntity): String {
        val intervalDesc = when (t.interval) {
            "once" -> "单次"
            "hourly" -> "每小时"
            "daily" -> "每天"
            "weekly" -> "每周"
            "cron" -> "Cron: ${t.cronExpr}"
            else -> t.interval
        }
        return "• ${t.name}[id=${t.id}]\n  间隔: $intervalDesc | 下次: ${formatTimestamp(t.nextRunAt)} | ${if (t.enabled) "启用" else "禁用"}"
    }

    /** 创建定时任务。 */
    suspend fun execScheduledTaskCreate(args: Map<String, String>): ToolOutcome {
        val name = args["name"]?.takeIf { it.isNotBlank() }
            ?: return ToolOutcome.error("缺少必填参数: name")
        val prompt = args["prompt"]?.takeIf { it.isNotBlank() }
            ?: return ToolOutcome.error("缺少必填参数: prompt")
        val interval = args["interval"]?.takeIf { it.isNotBlank() } ?: "daily"
        val cronExpr = args["cron_expr"] ?: ""
        val assistantId = args["assistant_id"]?.takeIf { it.isNotBlank() } ?: "default"
        val conditionType = args["condition_type"]?.takeIf { it.isNotBlank() } ?: "always"

        if (interval == "cron" && cronExpr.isBlank()) {
            return ToolOutcome.error("interval=cron 时必须提供 cron_expr")
        }

        val conditionJson =
            buildConditionJson(
                conditionType = conditionType,
                params = conditionParamsOf(args),
            ) ?: return ToolOutcome.error(conditionErrorHint(conditionType))
        if (interval == "once" && conditionJson.toCondition().type == A.BATTERY_CHANGE) return ToolOutcome.error(BATTERY_CHANGE_RECURRING)
        val action = resultOf { resolveAction(args, name, prompt, existing = null) }
        if (action is Result.Error) return ToolOutcome.error("动作配置无效：${action.message}")
        val configuredAction = action.getOrThrow()

        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val task = ScheduledTaskEntity(
            id = id,
            name = name,
            prompt = prompt,
            assistantId = assistantId,
            interval = interval,
            cronExpr = cronExpr,
            enabled = true,
            nextRunAt = ScheduledTaskRunner.initialNextRunAt(interval, cronExpr, now),
            createdAt = now,
            updatedAt = now,
            actionType = configuredAction.type,
            actionConfigJson = configuredAction.json,
            conditionJson = conditionJson,
            createdBy = "assistant",
        )
        MuseDb.get(context).scheduledTaskDao().upsert(task)
        return ToolOutcome.ok("已创建定时任务: ${task.name}[id=$id] (间隔=$interval, 条件=${describeCondition(
            conditionJson,
        )}, 下次执行=${formatTimestamp(task.nextRunAt)})", mapOf("taskId" to id))
    }

    /** 列出定时任务。 */
    suspend fun execScheduledTaskList(args: Map<String, String>): String {
        val enabledOnly = args["enabled"]?.let { it.equals("true", ignoreCase = true) }
        val limit = args["limit"]?.toIntOrNull()?.takeIf { it > 0 } ?: 20
        val all = MuseDb.get(context).scheduledTaskDao().getAll()
        val filtered = when (enabledOnly) {
            true -> all.filter { it.enabled }
            false -> all.filter { !it.enabled }
            null -> all
        }.take(limit)
        if (filtered.isEmpty()) return "暂无定时任务"
        val sb = StringBuilder("定时任务 (${filtered.size}):\n")
        filtered.forEach { sb.appendLine(formatScheduledTask(it)) }
        return sb.toString().trimEnd()
    }

    /** 更新定时任务。仅传需要修改的字段,未传字段保留原值。 */
    suspend fun execScheduledTaskUpdate(args: Map<String, String>): ToolOutcome {
        val id = args["id"]?.takeIf { it.isNotBlank() }
            ?: return ToolOutcome.error("缺少必填参数: id")
        val dao = MuseDb.get(context).scheduledTaskDao()
        val existing = dao.getById(id) ?: return ToolOutcome.error("未找到任务: $id")
        val name = args["name"] ?: existing.name
        val prompt = args["prompt"] ?: existing.prompt
        val interval = args["interval"] ?: existing.interval
        val cronExpr = args["cron_expr"] ?: existing.cronExpr
        val enabled = args["enabled"]?.let { it.equals("true", ignoreCase = true) } ?: existing.enabled

        if (interval == "cron" && cronExpr.isBlank()) {
            return ToolOutcome.error("interval=cron 时必须提供 cron_expr")
        }

        val now = System.currentTimeMillis()
        // 条件:显式传 condition_type 才改;传了就要求参数齐全,不允许只写 type。
        val conditionUpdate = resolveConditionUpdate(args, existing.conditionJson)
        if (conditionUpdate.error != null) return ToolOutcome.error(conditionUpdate.error)
        val newConditionJson = conditionUpdate.json
        if (interval == "once" && newConditionJson.toCondition().type == A.BATTERY_CHANGE) return ToolOutcome.error(BATTERY_CHANGE_RECURRING)
        val action = resultOf { resolveAction(args, name, prompt, existing) }
        if (action is Result.Error) return ToolOutcome.error("动作配置无效：${action.message}")
        val configuredAction = action.getOrThrow()
        // 间隔或 cron 表达式变化时重新计算下次执行时间;仅切换 enabled 不重算
        val nextRunAt = if (interval != existing.interval || cronExpr != existing.cronExpr) {
            ScheduledTaskRunner.initialNextRunAt(interval, cronExpr, now)
        } else {
            existing.nextRunAt
        }
        val updated = existing.copy(
            name = name,
            prompt = prompt,
            interval = interval,
            cronExpr = cronExpr,
            enabled = enabled,
            nextRunAt = nextRunAt,
            updatedAt = now,
            conditionJson = newConditionJson,
            actionType = configuredAction.type,
            actionConfigJson = configuredAction.json,
        )
        if (!dao.saveConfiguration(updated, existing)) return ToolOutcome.error("任务正在执行或已更新，请查询任务后重试: $id")
        return ToolOutcome.ok("已更新定时任务: ${updated.name}[id=$id]", mapOf("taskId" to id))
    }

    /** 条件更新的解析结果:要么给出新 JSON,要么给出拒绝原因。 */
    private data class ConditionUpdate(val json: String, val error: String? = null)

    /** 解析 update 里的条件改动。未传 condition_type 时保持原值。 */
    private fun resolveConditionUpdate(args: Map<String, String>, current: String): ConditionUpdate {
        val type = args["condition_type"]?.takeIf { it.isNotBlank() }
        val json = type?.let { buildConditionJson(conditionType = it, params = conditionParamsOf(args)) }
        return when {
            type == null -> ConditionUpdate(current)
            json == null -> ConditionUpdate(current, conditionErrorHint(type))
            else -> ConditionUpdate(json)
        }
    }

    /** 删除定时任务。 */
    suspend fun execScheduledTaskDelete(args: Map<String, String>): String {
        val id = args["id"]?.takeIf { it.isNotBlank() }
            ?: return "缺少必填参数: id"
        val dao = MuseDb.get(context).scheduledTaskDao()
        val existing = dao.getById(id) ?: return "未找到任务: $id"
        dao.delete(id)
        return "已删除定时任务: ${existing.name}[id=$id]"
    }

    /** 立即执行一次定时任务(把 next_run_at 设为现在,下一轮轮询执行)。 */
    suspend fun execScheduledTaskExecute(args: Map<String, String>): String {
        val id = args["id"]?.takeIf { it.isNotBlank() }
            ?: return "缺少必填参数: id"
        val dao = MuseDb.get(context).scheduledTaskDao()
        val existing = dao.getById(id) ?: return "未找到任务: $id"
        if (!existing.enabled) return "任务已禁用,请先启用后再执行: $id"
        if (existing.nextRunAt == SCHEDULED_TASK_IN_PROGRESS) return "任务正在执行: $id"
        // 触发下一轮轮询执行(最多 60 秒内由 ScheduledTaskRunner 拾取)
        if (dao.triggerNextTasks(listOf(id), requireEnabled = true) == 0) return "任务状态已变化，请查询任务后重试: $id"
        return "已触发任务执行: ${existing.name}[id=$id],将在下一轮轮询中执行"
    }

    /** 查询定时任务执行历史。 */
    suspend fun execScheduledTaskGetHistory(args: Map<String, String>, executionContext: ToolExecutionContext?): ToolOutcome {
        val id = args["id"]?.takeIf { it.isNotBlank() }
            ?: return ToolOutcome.error("缺少必填参数: id")
        val limit = args["limit"]?.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(100) ?: 10
        val db = MuseDb.get(context)
        val executionId = args["execution_id"]?.trim()?.takeIf { it.isNotEmpty() }
        if (executionId != null) return db.withTransaction {
            val task = db.scheduledTaskDao().getById(id) ?: return@withTransaction ToolOutcome.error("未找到任务: $id")
            val execution = db.scheduledTaskExecutionDao().getExecution(task.id, executionId)
                ?: return@withTransaction ToolOutcome.error("此任务没有这条执行记录: $executionId")
            val full = mayReadExecution(execution, executionContext)
            val heading = if (full) "执行详情" else "执行摘要（完整结果可在定时任务设置中查看）"
            ToolOutcome.ok(
                "$heading (任务=${task.name}):\n${formatExecution(execution, exact = full)}",
                mapOf("taskId" to task.id, "executionId" to execution.id, "status" to execution.status, "fullResult" to full),
            )
        }
        val existing = db.scheduledTaskDao().getById(id) ?: return ToolOutcome.error("未找到任务: $id")
        val records = db.scheduledTaskExecutionDao().queryByTaskId(id, limit)
        if (records.isEmpty()) return ToolOutcome.ok("任务 ${existing.name}[id=$id] 暂无执行历史")
        return ToolOutcome.ok(records.joinToString("\n", prefix = "执行历史 (任务=${existing.name}):\n") {
            formatExecution(it, exact = false)
        })
    }

    private fun formatExecution(execution: ScheduledTaskExecutionEntity, exact: Boolean): String {
        val time = fmtDateTimeMin.get()?.format(Date(execution.executedAt)) ?: "未知"
        val summary = if (exact) execution.replySummary else execution.replySummary.take(80)
        val detail = when (execution.status) {
            "success" -> "成功: $summary"
            "failed" -> "失败: ${execution.errorMessage}"
            "skipped" -> "跳过: ${summary.ifBlank { "条件不满足" }}"
            ScheduledTaskRunner.STATUS_MISSED -> "错过执行: $summary"
            else -> execution.status
        }
        val notice = when (execution.scheduledNoticeStatus) {
            ScheduledTaskNoticeStatus.SENT -> " | 通知已发送"
            ScheduledTaskNoticeStatus.RETRY -> " | 通知待重试"
            ScheduledTaskNoticeStatus.PENDING -> " | 通知待发送"
            null -> ""
        }
        return "• [$time] [执行编号=${execution.id}] $detail$notice"
    }

    companion object {
        private val A = io.zer0.muse.data.schedule.AutomationConfig.Condition
        private const val BATTERY_CHANGE_RECURRING = "电量变化条件需要重复执行的任务，首次到期只记录电量"
        private val ACTION_FIELDS = setOf("action_type", "note_title", "note_content", "note_tags", "notify_title", "notify_message", "tool_id", "tool_params")

        internal fun mayReadExecution(execution: ScheduledTaskExecutionEntity, context: ToolExecutionContext?): Boolean {
            if (context == null || context.isSubagentContext || context.sessionId.isNullOrBlank()) return false
            return (execution.resultAssistantId.isNotBlank() && context.assistantId == execution.resultAssistantId) ||
                (execution.resultSessionId.isNotBlank() && context.sessionId == execution.resultSessionId)
        }

        internal data class ResolvedAction(val type: String, val json: String)

        internal fun resolveAction(args: Map<String, String>, name: String, prompt: String, existing: ScheduledTaskEntity?): ResolvedAction {
            if (existing != null && args.keys.none { it in ACTION_FIELDS }) {
                return ResolvedAction(existing.actionType, existing.actionConfigJson)
            }
            val type = args["action_type"]?.trim()?.takeIf(String::isNotEmpty) ?: existing?.actionType ?: Action.AI_PROMPT
            val saved = existing?.takeIf { it.actionType == type }?.let { readScheduledActionConfig(type, it.actionConfigJson).config }
            val config = when (type) {
                Action.AI_PROMPT -> return ResolvedAction(type, "")
                Action.CREATE_QUICK_NOTE -> mapOf(
                    "title" to (args["note_title"]?.let(::JsonPrimitive) ?: saved?.get("title") ?: JsonPrimitive(name)),
                    "content" to (args["note_content"]?.let(::JsonPrimitive) ?: saved?.get("content") ?: JsonPrimitive(prompt)),
                    "tags" to (args["note_tags"]?.let(::JsonPrimitive) ?: saved?.get("tags") ?: JsonPrimitive("")),
                )
                Action.NOTIFY -> mapOf(
                    "title" to (args["notify_title"]?.let(::JsonPrimitive) ?: saved?.get("title") ?: JsonPrimitive(name)),
                    "message" to (args["notify_message"]?.let(::JsonPrimitive) ?: saved?.get("message") ?: JsonPrimitive(prompt)),
                )
                Action.CALL_TOOL -> {
                    val tool = args["tool_id"]?.trim()?.let(::JsonPrimitive) ?: saved?.get("toolId")
                        ?: throw IllegalArgumentException("call_tool 需要 tool_id")
                    val params = args["tool_params"]?.let(::parseScheduledToolParameters) ?: saved?.get("params") ?: JsonObject(emptyMap())
                    mapOf("toolId" to tool, "params" to params)
                }
                else -> throw IllegalArgumentException("不支持的定时任务动作: $type")
            }
            val json = Action(type, JsonObject(config)).toJson()
            decodeScheduledAction(type, json)
            return ResolvedAction(type, json)
        }

        /** 从工具参数里取条件参数。 */
        internal fun conditionParamsOf(args: Map<String, String>): ConditionParams = ConditionParams(
            startHour = args["condition_start_hour"],
            endHour = args["condition_end_hour"],
            keyword = args["condition_keyword"],
            tag = args["condition_tag"],
            minLevel = args["condition_min_level"],
            changePoints = args["condition_change_points"],
        )

        /** 条件参数集合。用具名对象而非 6 个并列参数,调用点不会错位。 */
        internal data class ConditionParams(
            val startHour: String? = null,
            val endHour: String? = null,
            val keyword: String? = null,
            val tag: String? = null,
            val minLevel: String? = null,
            val changePoints: String? = null,
        )

        /**
         * 按条件类型拼 conditionJson。
         *
         * 此前所有非 always 类型都只写 `{"type":"x"}`,参数全缺:
         * time_range 缺 startHour/endHour 会退化成 0..23(恒真),contains 缺 keyword 直接恒假。
         * 模型以为设了条件,实际没设 —— 属于「以为能用结果用不了」。
         *
         * @return null 表示该类型缺必填参数,调用方应拒绝创建并提示怎么补。
         */
        internal fun buildConditionJson(conditionType: String, params: ConditionParams = ConditionParams()): String? {
            val type = conditionType.trim().ifBlank { A.ALWAYS }
            return if (type == A.ALWAYS) "" else buildNonAlwaysCondition(type, params)
        }

        /** 非 always 分支:参数不合格返回 null,合格返回完整 JSON。 */
        private fun buildNonAlwaysCondition(type: String, params: ConditionParams): String? {
            val config = configFor(type, params) ?: return null
            return kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive(type))
                put("config", configJson(config))
            }.toString()
        }

        /** 条件参数对象;数值参数写成数字,Runtime 侧按 toString 再解析,两种都能读。 */
        private fun configJson(config: Map<String, String>): kotlinx.serialization.json.JsonObject =
            kotlinx.serialization.json.buildJsonObject {
                config.forEach { (k, v) ->
                    val asInt = v.toIntOrNull()
                    put(
                        k,
                        if (asInt != null) {
                            kotlinx.serialization.json.JsonPrimitive(asInt)
                        } else {
                            kotlinx.serialization.json.JsonPrimitive(v)
                        },
                    )
                }
            }

        /**
         * 各条件类型的参数校验与取值。
         *
         * @return null 表示参数不合格;空 Map 表示该类型不需要额外参数。
         */
        private fun configFor(type: String, params: ConditionParams): Map<String, String>? = when (type) {
            A.TIME_RANGE -> timeRangeConfig(params)
            A.CONTAINS -> params.keyword?.trim().takeUnless { it.isNullOrEmpty() }?.let { mapOf("keyword" to it) }
            A.QUICK_NOTE_EXISTS -> quickNoteConfig(params)
            A.BATTERY_LEVEL -> batteryConfig(params)
            A.BATTERY_CHANGE -> params.changePoints?.trim()?.toIntOrNull()?.takeIf { it in 1..100 }
                ?.let { mapOf("changePoints" to it.toString()) }
            A.CHARGING, A.NETWORK_AVAILABLE -> emptyMap()
            else -> null
        }

        private fun timeRangeConfig(params: ConditionParams): Map<String, String>? {
            val start = params.startHour?.trim()?.toIntOrNull()
            val end = params.endHour?.trim()?.toIntOrNull()
            val valid = start != null && end != null && start in 0..23 && end in 0..23
            return if (valid) mapOf("startHour" to start.toString(), "endHour" to end.toString()) else null
        }

        private fun quickNoteConfig(params: ConditionParams): Map<String, String>? {
            val keyword = params.keyword?.trim().orEmpty()
            val tag = params.tag?.trim().orEmpty()
            // 两者至少有其一,否则「存在任意笔记」等于恒真
            if (keyword.isEmpty() && tag.isEmpty()) return null
            return buildMap {
                if (keyword.isNotEmpty()) put("keyword", keyword)
                if (tag.isNotEmpty()) put("tag", tag)
            }
        }

        private fun batteryConfig(params: ConditionParams): Map<String, String>? {
            val level = params.minLevel?.trim()?.toIntOrNull()
            return level?.takeIf { it in 1..100 }?.let { mapOf("minLevel" to it.toString()) }
        }

        /** 条件参数缺失时给模型可执行指引,而不是一句「参数不合法」。 */
        private fun conditionErrorHint(conditionType: String): String = when (conditionType.trim()) {
            A.TIME_RANGE ->
                "condition_type=time_range 需要 condition_start_hour 与 condition_end_hour(0-23)"
            A.CONTAINS ->
                "condition_type=contains 需要 condition_keyword"
            A.QUICK_NOTE_EXISTS ->
                "condition_type=quick_note_exists 需要 condition_keyword 或 condition_tag 至少一个"
            A.BATTERY_LEVEL ->
                "condition_type=battery_level 需要 condition_min_level(1-100)"
            A.BATTERY_CHANGE ->
                "condition_type=battery_change 需要 condition_change_points(1-100)，并使用重复执行间隔"
            else -> "不支持的条件类型: $conditionType(可用: always/network_available/time_range/contains/quick_note_exists/battery_level/battery_change/charging)"
        }

        /** 给用户/模型看的一行条件摘要。 */
        private fun describeCondition(conditionJson: String): String {
            if (conditionJson.isBlank()) return "总是执行"
            return runCatching {
                val cond = A.serializer()
                val parsed = io.zer0.common.AppJson.decodeFromString(cond, conditionJson)
                val cfg = parsed.config.entries.joinToString(",") { "${it.key}=${it.value.toString().trim('"')}" }
                if (cfg.isBlank()) parsed.type else "${parsed.type}($cfg)"
            }.getOrDefault("已配置")
        }
    }
}
