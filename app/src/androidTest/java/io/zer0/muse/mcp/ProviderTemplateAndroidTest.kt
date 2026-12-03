package io.zer0.muse.mcp

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.zer0.ai.core.ProviderTemplateEngine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderTemplateAndroidTest {
    @Test
    fun customProviderTemplatesInitializeOnAndroid() {
        val request = ProviderTemplateEngine.renderRequestTemplate(
            """{"model":"{{model}}"}""",
            mapOf("model" to JsonPrimitive("fixture")),
        )
        assertEquals("""{"model":"fixture"}""", request)
        assertEquals(
            JsonPrimitive("echo"),
            ProviderTemplateEngine.extractByPath(Json.parseToJsonElement("""{"chunks":[{"text":"echo"}]}"""), "$.chunks[0].text"),
        )
    }
}
