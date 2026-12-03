package io.zer0.muse.data.agentbot

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.data.skill.SkillEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.security.MessageDigest

@Serializable
data class TeachAppVersion(
    val packageName: String,
    val code: Long,
    val name: String,
) {
    val label: String get() = if (name.isBlank()) code.toString() else "$name ($code)"
}

fun interface TeachAppVersionReader {
    fun read(packageName: String): TeachAppVersion?

    companion object {
        fun installed(context: Context): TeachAppVersionReader = TeachAppVersionReader { packageName ->
            val info = try {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                // 用户未安装的应用和系统未授权查询的应用都无法获取版本。
                return@TeachAppVersionReader null
            } catch (error: SecurityException) {
                Logger.w("TeachAppVersionReader", "无法核对示范所用应用的版本", error)
                return@TeachAppVersionReader null
            }
            TeachAppVersion(packageName, PackageInfoCompat.getLongVersionCode(info), info.versionName.orEmpty())
        }
    }
}

internal object TeachSkillTrial {
    @Serializable
    data class Step(
        val index: Int,
        val action: String,
        val actionKind: String,
        val targetPackage: String,
        val requiresConfirmation: Boolean,
        val appVersion: TeachAppVersion?,
        val selectorMatchCount: Int?,
    )

    enum class Outcome {
        RECORDED_PAGE,
        UNIQUE_CONTROL,
        MISSING_CONTROL,
        AMBIGUOUS_CONTROL,
        CONTROL_UNVERIFIED,
        PAGE_UNVERIFIED,
        MANUAL_STEP,
        VERSION_CHANGED,
        VERSION_UNVERIFIED,
    }

    fun fromCompiled(steps: List<TeachSkillCompiler.CompiledStep>): List<Step> = steps.map {
        Step(
            index = it.index,
            action = it.action,
            actionKind = it.actionKind,
            targetPackage = it.targetPackage,
            requiresConfirmation = it.requiresConfirmation,
            appVersion = it.appVersion,
            selectorMatchCount = it.selectorMatchCount,
        )
    }

    fun run(steps: List<Step>, reader: TeachAppVersionReader): Map<Int, Outcome> {
        val installed = steps.map { it.targetPackage }.filter(String::isNotBlank).distinct().associateWith(reader::read)
        // 只推进沙盒里的应用上下文。手动步骤或失效路径会使后续页面上下文不再可信。
        var currentPackage = steps.firstOrNull()?.targetPackage.orEmpty()
        return steps.associate { step ->
            val outcome = when {
                step.requiresConfirmation || step.actionKind !in SUPPORTED_ACTIONS -> Outcome.MANUAL_STEP
                step.appVersion == null || installed[step.targetPackage] == null -> Outcome.VERSION_UNVERIFIED
                installed[step.targetPackage] != step.appVersion -> Outcome.VERSION_CHANGED
                step.actionKind == "window_changed" -> Outcome.RECORDED_PAGE
                currentPackage != step.targetPackage -> Outcome.PAGE_UNVERIFIED
                else -> when (step.selectorMatchCount) {
                    null -> Outcome.CONTROL_UNVERIFIED
                    0 -> Outcome.MISSING_CONTROL
                    1 -> Outcome.UNIQUE_CONTROL
                    else -> Outcome.AMBIGUOUS_CONTROL
                }
            }
            currentPackage = when (outcome) {
                Outcome.RECORDED_PAGE, Outcome.UNIQUE_CONTROL -> step.targetPackage
                else -> ""
            }
            step.index to outcome
        }
    }

    private val SUPPORTED_ACTIONS = setOf("click", "window_changed")
}

internal object TeachSkillCompatibility {
    @Serializable
    private data class Profile(val implementationDigest: String, val steps: List<TeachSkillTrial.Step>)

    fun encode(implementation: String, steps: List<TeachSkillCompiler.CompiledStep>): String {
        if (steps.isEmpty()) return ""
        return AppJson.encodeToString(
            Profile.serializer(), Profile(digest(implementation), TeachSkillTrial.fromCompiled(steps)),
        )
    }

    fun trialSteps(skill: SkillEntity): List<TeachSkillTrial.Step> {
        if (skill.teachProfileJson.isBlank()) return emptyList()
        val profile = try {
            AppJson.decodeFromString(Profile.serializer(), skill.teachProfileJson)
        } catch (error: SerializationException) {
            Logger.w("TeachSkillCompatibility", "无法读取示范技能的试跑记录", error)
            return emptyList()
        }
        return profile.steps.takeIf { profile.implementationDigest == digest(skill.implementationKotlin) }.orEmpty()
    }

    fun annotate(skill: SkillEntity, instructions: String, reader: TeachAppVersionReader): String {
        val versions = trialSteps(skill).filter { it.targetPackage.isNotBlank() }
            .map { it.targetPackage to it.appVersion }.distinct()
        val installed = versions.map { it.first }.distinct().associateWith(reader::read)
        val warnings = versions.mapNotNull { (pkg, recorded) ->
            val current = installed[pkg]
            when {
                recorded == null -> "$pkg（未取得录制时的应用版本）"
                current == recorded -> null
                current == null -> "$pkg（录制时 ${recorded.label}，当前版本无法核对）"
                else -> "$pkg（录制时 ${recorded.label}，当前 ${current.label}）"
            }
        }
        if (warnings.isEmpty()) return instructions
        return buildString {
            appendLine("以下应用的版本与录制时不同或无法核对。运行前告知用户，请用户确认路径仍适用。")
            warnings.forEach { appendLine("- $it") }
            appendLine()
            append(instructions)
        }
    }

    private fun digest(implementation: String): String = MessageDigest.getInstance("SHA-256")
        .digest(implementation.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
}
