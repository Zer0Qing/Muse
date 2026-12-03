package io.zer0.muse.ui.agentbot

import io.zer0.muse.ui.common.form.MuseCheckbox
import io.zer0.muse.ui.common.form.MuseTextAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.zer0.muse.R
import io.zer0.muse.data.agentbot.TeachAppVersionReader
import io.zer0.muse.data.agentbot.TeachSkillCompatibility
import io.zer0.muse.data.agentbot.TeachSkillCompiler
import io.zer0.muse.data.agentbot.TeachSkillTrial
import io.zer0.muse.data.skill.SkillEntity
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseTextField
import io.zer0.muse.ui.theme.MuseSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class TeachRecordingTarget(
    val scope: ReplyPreferenceScope,
    val assistantName: String,
    val spaceName: String,
)

internal data class TeachSkillReview(
    val target: TeachRecordingTarget,
    val compiled: TeachSkillCompiler.CompiledSkill,
    val saving: Boolean = false,
    val error: Int? = null,
)

@Composable
internal fun TeachSkillReviewDialog(
    review: TeachSkillReview,
    onDismiss: () -> Unit,
    onSave: (String, Set<Int>) -> Unit,
) {
    val compiled = review.compiled
    val scopeChanged = review.error == R.string.agent_hub_teach_scope_changed
    var title by remember(compiled.skill.id) { mutableStateOf(compiled.title) }
    var steps by remember(compiled.skill.id) {
        mutableStateOf(compiled.steps.map { it.index }.toSet())
    }
    val context = LocalContext.current.applicationContext
    var trialRequested by remember(compiled.skill.id, steps) { mutableStateOf(false) }
    var trial by remember(compiled.skill.id, steps) { mutableStateOf<Map<Int, TeachSkillTrial.Outcome>>(emptyMap()) }
    LaunchedEffect(compiled.skill.id, steps, trialRequested) {
        if (!trialRequested) return@LaunchedEffect
        val selectedSteps = TeachSkillTrial.fromCompiled(compiled.steps.filter { it.index in steps })
        trial = withContext(Dispatchers.IO) {
            TeachSkillTrial.run(selectedSteps, TeachAppVersionReader.installed(context))
        }
        trialRequested = false
    }
    MuseDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.agent_hub_teach_review_title),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                MuseTextField(
                    value = title,
                    onValueChange = { title = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.common_name)) },
                    enabled = !review.saving,
                    singleLine = true,
                )
                Text(
                    stringResource(
                        R.string.agent_hub_teach_review_scoped_destination,
                        review.target.assistantName,
                        review.target.spaceName,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MuseTextAction(
                    text = stringResource(R.string.agent_hub_teach_trial_run),
                    enabled = steps.isNotEmpty() && !trialRequested && !review.saving,
                    onClick = {
                        trial = emptyMap()
                        trialRequested = true
                    },
                )
                Text(
                    stringResource(R.string.agent_hub_teach_trial_scope),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                compiled.steps.forEach { step ->
                    Row(verticalAlignment = Alignment.Top) {
                        MuseCheckbox(
                            checked = step.index in steps,
                            onCheckedChange = { include ->
                                steps = if (include) steps + step.index else steps - step.index
                            },
                            enabled = !review.saving,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(MuseSpacing.xs),
                        ) {
                            Text(step.action, style = MaterialTheme.typography.bodyMedium)
                            val detail = listOf(
                                step.targetApp, step.targetPackage, step.actionKind, step.targetText,
                                step.contentDesc, step.resourceIdHint,
                            ).filter(String::isNotBlank).distinct()
                            if (detail.isNotEmpty()) {
                                Text(detail.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                            }
                            step.appVersion?.let { version ->
                                Text(
                                    stringResource(R.string.agent_hub_teach_trial_recorded_version, version.label),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            trial[step.index]?.let { outcome ->
                                Text(stringResource(outcome.labelResource()), style = MaterialTheme.typography.bodySmall)
                            }
                            if (step.requiresConfirmation) {
                                Text(
                                    text = stringResource(R.string.agent_hub_teach_review_confirmation),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
                review.error?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmText = stringResource(R.string.agent_hub_teach_review_save),
        confirmEnabled = !review.saving && !scopeChanged && title.isNotBlank() && steps.isNotEmpty(),
        onConfirm = { onSave(title, steps) },
    )
}

@Composable
internal fun SavedTeachSkillTrialDialog(skill: SkillEntity, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val steps = remember(skill) { TeachSkillCompatibility.trialSteps(skill) }
    val trial by produceState<Map<Int, TeachSkillTrial.Outcome>?>(null, skill) {
        value = null
        value = withContext(Dispatchers.IO) {
            TeachSkillTrial.run(steps, TeachAppVersionReader.installed(context))
        }
    }
    MuseDialog(
        title = skill.name,
        onDismissRequest = onDismiss,
        dismissText = null,
        confirmText = stringResource(R.string.common_close),
        onConfirm = onDismiss,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(MuseSpacing.sm)) {
                Text(
                    stringResource(
                        if (steps.isEmpty()) R.string.agent_hub_teach_trial_no_recording
                        else R.string.agent_hub_teach_trial_scope,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                steps.forEach { step ->
                    Column {
                        Text(stringResource(R.string.agent_hub_teach_trial_step, step.index, step.action))
                        step.appVersion?.let {
                            Text(
                                stringResource(R.string.agent_hub_teach_trial_recorded_version, it.label),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        trial?.get(step.index)?.let { outcome ->
                            Text(stringResource(outcome.labelResource()), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
    )
}

private fun TeachSkillTrial.Outcome.labelResource(): Int = when (this) {
    TeachSkillTrial.Outcome.RECORDED_PAGE -> R.string.agent_hub_teach_trial_page
    TeachSkillTrial.Outcome.UNIQUE_CONTROL -> R.string.agent_hub_teach_trial_unique
    TeachSkillTrial.Outcome.MISSING_CONTROL -> R.string.agent_hub_teach_trial_missing
    TeachSkillTrial.Outcome.AMBIGUOUS_CONTROL -> R.string.agent_hub_teach_trial_ambiguous
    TeachSkillTrial.Outcome.CONTROL_UNVERIFIED -> R.string.agent_hub_teach_trial_control_unknown
    TeachSkillTrial.Outcome.PAGE_UNVERIFIED -> R.string.agent_hub_teach_trial_page_unknown
    TeachSkillTrial.Outcome.MANUAL_STEP -> R.string.agent_hub_teach_trial_manual
    TeachSkillTrial.Outcome.VERSION_CHANGED -> R.string.agent_hub_teach_trial_version_changed
    TeachSkillTrial.Outcome.VERSION_UNVERIFIED -> R.string.agent_hub_teach_trial_version_unknown
}
