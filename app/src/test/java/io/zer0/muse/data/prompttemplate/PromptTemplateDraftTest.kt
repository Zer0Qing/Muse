package io.zer0.muse.data.prompttemplate

import org.junit.Assert.assertEquals
import org.junit.Test

class PromptTemplateDraftTest {
    @Test
    fun customFieldsPreserveExistingBracesAndUserText() {
        val text = """{literal} {?主题} {？topic name} {{?escaped}} \{?escaped} {?主题}"""
        val draft = PromptTemplateDraft(PromptTemplate("custom_1", "test", "", text))
        val userText = "$" + "12 {?主题}"

        assertEquals(listOf("主题", "topic name"), draft.fields)
        assertEquals(
            "{literal} $userText reference {{?escaped}} \\{?escaped} $userText",
            draft.render(mapOf("主题" to userText, "topic name" to "reference")),
        )
    }

    @Test
    fun legacyBuiltInFieldsRemainFillableInsideCodeFences() {
        val draft = PromptTemplateDraft(
            PromptTemplate("bi_code_review", "test", "", "\u0060\u0060\u0060\n{Code}\n\u0060\u0060\u0060"),
        )

        assertEquals(listOf("Code"), draft.fields)
        assertEquals("\u0060\u0060\u0060\nval x = 1\n\u0060\u0060\u0060", draft.render(mapOf("Code" to "val x = 1")))
        assertEquals("\u0060\u0060\u0060\n{Code}\n\u0060\u0060\u0060", draft.render(mapOf("Code" to " ")))
    }
}
