package io.zer0.muse.data.agentbot

import io.zer0.muse.data.agentbot.TeachSkillTrial.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeachSkillTrialTest {
    private val version = TeachAppVersion("com.example.demo", 12L, "1.2")
    private val installed = TeachAppVersionReader { pkg -> version.takeIf { it.packageName == pkg } }

    @Test
    fun ambiguousControlInvalidatesPageUntilAnotherRecordedPage() {
        val result = trial(
            listOf(
                click(1, matches = 1),
                click(2, matches = 2),
                click(3, matches = 1),
                click(4, matches = null).copy(actionKind = "window_changed"),
                click(5, matches = 0),
            ),
        )

        assertEquals(
            mapOf(
                1 to Outcome.UNIQUE_CONTROL,
                2 to Outcome.AMBIGUOUS_CONTROL,
                3 to Outcome.PAGE_UNVERIFIED,
                4 to Outcome.RECORDED_PAGE,
                5 to Outcome.MISSING_CONTROL,
            ),
            result,
        )
    }

    @Test
    fun checksVersionEvidenceAndPreservesManualConfirmation() {
        val steps = listOf(
            click(1, matches = 1),
            click(2, matches = 1).copy(riskReason = "需要确认"),
        )
        val changed = TeachAppVersionReader { version.copy(code = 13L) }

        assertEquals(
            mapOf(1 to Outcome.VERSION_CHANGED, 2 to Outcome.MANUAL_STEP),
            trial(steps, changed),
        )
        assertEquals(Outcome.VERSION_UNVERIFIED, trial(steps, TeachAppVersionReader { null })[1])
        assertEquals(
            Outcome.VERSION_UNVERIFIED,
            trial(listOf(steps.first().copy(appVersion = null)))[1],
        )
        assertEquals(
            Outcome.CONTROL_UNVERIFIED,
            trial(listOf(click(1, matches = null)))[1],
        )
    }

    @Test
    fun typedDraftPreservesSelectorEvidenceAndRetainedVersionsOnly() = runBlocking {
        val otherVersion = version.copy(packageName = "com.example.other")
        val recorder = AgentTeachRecorder()
        recorder.start("bot", "示范")
        recorder.recordStructuredStep(
            action = "查看 A; B", targetPackage = version.packageName, actionKind = "click",
            resourceIdHint = "search", contentDesc = "A; B [最近]", appVersion = version, selectorMatchCount = 1,
        )
        recorder.recordStructuredStep(
            action = "查看详情", targetPackage = otherVersion.packageName,
            actionKind = "click", appVersion = otherVersion,
        )
        val compiler = TeachSkillCompiler()
        val compiled = compiler.compileDetailed(requireNotNull(recorder.finish()))
        val revised = requireNotNull(compiler.revise(compiled, "查看", setOf(1)))
        val saved = revised.skill
        val step = revised.steps.single()

        assertEquals("A; B [最近]", step.contentDesc)
        val restoredSteps = TeachSkillCompatibility.trialSteps(saved)
        assertEquals(listOf(version.packageName), restoredSteps.map { it.targetPackage })
        assertEquals(Outcome.UNIQUE_CONTROL, TeachSkillTrial.run(restoredSteps, installed)[step.index])
        assertEquals(revised.executionPrompt, TeachSkillCompatibility.annotate(saved, revised.executionPrompt, installed))
        val warnings = TeachSkillCompatibility.annotate(saved, revised.executionPrompt, TeachAppVersionReader { null })
        assertTrue(warnings.contains("版本无法核对"))
        assertTrue(warnings.contains(version.packageName))
        assertFalse(warnings.contains(otherVersion.packageName))
        val edited = saved.copy(implementationKotlin = "prompt:changed")
        assertEquals("changed", TeachSkillCompatibility.annotate(edited, "changed", TeachAppVersionReader { null }))
        assertTrue(TeachSkillCompatibility.trialSteps(edited).isEmpty())
    }

    private fun trial(
        steps: List<TeachSkillCompiler.CompiledStep>,
        reader: TeachAppVersionReader = installed,
    ): Map<Int, Outcome> = TeachSkillTrial.run(TeachSkillTrial.fromCompiled(steps), reader)

    private fun click(index: Int, matches: Int?) = TeachSkillCompiler.CompiledStep(
        index = index, action = "查看", targetApp = "示例应用", targetPackage = version.packageName,
        resourceIdHint = "search", actionKind = "click", appVersion = version, selectorMatchCount = matches,
    )
}
