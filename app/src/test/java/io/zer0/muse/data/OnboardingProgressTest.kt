package io.zer0.muse.data

import org.junit.Assert.assertEquals
import org.junit.Test

class OnboardingProgressTest {
    @Test
    fun `resume model selection requires the verified connection`() {
        val progress = OnboardingProgress(OnboardingProgress.MODEL)
        assertEquals(OnboardingProgress.MODEL, progress.resumablePage(hasVerifiedConnection = true))
        assertEquals(OnboardingProgress.PROVIDER, progress.resumablePage(hasVerifiedConnection = false))
    }

    @Test
    fun `skipping provider setup does not strand the user on an empty model page`() {
        val progress = OnboardingProgress(OnboardingProgress.THEME, providerSkipped = true)
        assertEquals(OnboardingProgress.THEME, progress.resumablePage(hasVerifiedConnection = false))
        assertEquals(OnboardingProgress.PROVIDER - 1, progress.previousPage(hasVerifiedConnection = false))
        val model = progress.copy(page = OnboardingProgress.MODEL)
        assertEquals(OnboardingProgress.THEME, model.resumablePage(hasVerifiedConnection = false))
    }
}
