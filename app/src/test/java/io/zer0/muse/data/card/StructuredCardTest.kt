package io.zer0.muse.data.card

import io.zer0.muse.tools.ShowCardTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StructuredCardTest {
    @Test
    fun comparisonRequiresOneValueForEveryOption() {
        val template = CardTemplate.COMPARISON
        val data = """{"options":["A","B"],"rows":[{"label":"Price","values":["Free","Paid"]}]}"""
        val card = requireNotNull(StructuredCard.supportedData(template, data, "Plans"))
        assertEquals("Plans", card.title)
        assertEquals(template to "Plans", StructuredCard.fromBinding(card.boundData(template)))
        assertNull(StructuredCard.supportedData(template, data.replace(",\"Paid\"", ""), "Plans"))
        assertNull(StructuredCard.supportedData(template, data.replace("\"Free\"", "10"), "Plans"))
    }

    @Test
    fun checklistRejectsDuplicateIdsAndIgnoresModelCompletionState() {
        val template = CardTemplate.CHECKLIST
        val item = """{"id":"book","label":"Book a ticket","checked":true}"""
        val data = """{"items":[$item],"checked":["book"]}"""
        val card = requireNotNull(StructuredCard.supportedData(template, data, "Trip"))
        assertEquals(setOf("book"), card.itemIds)
        assertFalse(card.data.toString().contains("checked"))
        assertNull(StructuredCard.supportedData(template, """{"items":[$item,$item]}""", "Trip"))
        assertNull(StructuredCard.supportedData(template, data.replace("book", "../book"), "Trip"))
        assertNull(StructuredCard.supportedData(template, """{"items":[]}""", "Trip"))
    }

    @Test
    fun showCardValidatesTemplatesWithoutReplacingCustomHtmlPath() {
        val args = mapOf(
            "title" to "Trip",
            "template" to "checklist",
            "data" to """{"items":[{"id":"book","label":"Book a ticket"}]}""",
        )
        assertTrue(ShowCardTool.execute(args, "m1").contains("prepared for display"))
        assertTrue(ShowCardTool.execute(args, "m1").contains("message m1"))
        assertTrue(ShowCardTool.execute(args + ("code" to "<p>Omit this</p>")).startsWith("Error:"))
        assertTrue(ShowCardTool.execute(args + ("template" to "unknown")).startsWith("Error:"))
        assertTrue(ShowCardTool.execute(mapOf("title" to "Custom", "code" to "<p>Hi</p>")).contains("rendered"))
    }
}
