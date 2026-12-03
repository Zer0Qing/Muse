package io.zer0.muse.mcp

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.zer0.muse.R
import io.zer0.muse.ui.settings.McpMarketPage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class McpMarketAndroidTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun openingMarketInitializesFeaturedEntriesOnAndroid() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        compose.setContent {
            McpMarketPage(onBack = {}, onOpenServer = {}, onOpenRuntime = {})
        }

        compose.onNodeWithText(context.getString(R.string.mcp_market_title)).assertExists()
        assertEquals(
            listOf("DeepWiki", "GitHub", "Notion"),
            McpMarketDirectory.featured.map { it.title },
        )
    }
}
