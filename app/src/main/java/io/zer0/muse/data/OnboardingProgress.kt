package io.zer0.muse.data

import io.zer0.ai.core.ProviderConfig

internal data class OnboardingProgress(
    val page: Int = WELCOME,
    val providerSkipped: Boolean = false,
) {
    fun resumablePage(hasVerifiedConnection: Boolean): Int {
        val savedPage = page.coerceIn(WELCOME, FINISH)
        return if (savedPage == MODEL && !hasVerifiedConnection) {
            if (providerSkipped) THEME else PROVIDER
        } else {
            savedPage
        }
    }

    fun previousPage(hasVerifiedConnection: Boolean): Int = when {
        page in MODEL..THEME && providerSkipped -> PROVIDER - 1
        page == THEME && !hasVerifiedConnection -> PROVIDER
        else -> (page - 1).coerceAtLeast(WELCOME)
    }

    companion object {
        const val WELCOME = 0
        const val PROVIDER = 5
        const val MODEL = 6
        const val THEME = 7
        const val FINISH = 9
    }
}

internal data class VerifiedOnboardingConnection(
    val provider: ProviderConfig,
    val modelId: String,
)

internal data class OnboardingResume(
    val progress: OnboardingProgress,
    val connection: VerifiedOnboardingConnection?,
)
