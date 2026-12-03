package io.zer0.muse.data.artifact

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.ZipInputStream

class WorkspaceDocumentWriterTest {
    @Test
    fun wordFilePackagesEscapedParagraphs() {
        val parts = readZip(WorkspaceDocumentWriter.docx("A & B", "第一段\n<第二段>"))

        assertEquals(setOf("[Content_Types].xml", "_rels/.rels", "word/document.xml"), parts.keys)
        assertTrue(parts.getValue("_rels/.rels").contains("word/document.xml"))
        val xml = parts.getValue("word/document.xml")
        assertTrue(xml.contains("A &amp; B"))
        assertTrue(xml.contains("第一段"))
        assertTrue(xml.contains("&lt;第二段&gt;"))
    }

    @Test
    fun spreadsheetKeepsNumbersBooleansAndTextAsTheirOwnCellKinds() {
        val table = WorkspaceDocumentTable(
            listOf("数值", "备注", "是否确认", "留空"),
            listOf(listOf(JsonPrimitive(-7), JsonPrimitive("=total"), JsonPrimitive(true), JsonNull)),
        )
        val parts = readZip(WorkspaceDocumentWriter.xlsx(table))
        assertTrue(parts.getValue("xl/_rels/workbook.xml.rels").contains("worksheets/sheet1.xml"))
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertTrue(sheet.contains("<c r=\"A2\"><v>-7</v></c>"))
        assertTrue(sheet.contains("<c r=\"B2\" t=\"inlineStr\"><is><t xml:space=\"preserve\">=total</t>"))
        assertTrue(sheet.contains("<c r=\"C2\" t=\"b\"><v>1</v></c>"))
        assertFalse(sheet.contains("<f>"))
        assertFalse(sheet.contains("r=\"D2\""))
    }

    @Test
    fun chartEscapesLabelsAndRejectsMalformedRows() {
        val table = WorkspaceDocumentTable(
            listOf("Category", "Value"),
            listOf(listOf(JsonPrimitive("<A&B>"), JsonPrimitive(-3)), listOf(JsonPrimitive("C"), JsonPrimitive(6))),
        )
        val svg = WorkspaceDocumentWriter.chart("Two bars", table).decodeToString()
        assertTrue(svg.startsWith("<svg"))
        assertTrue(svg.contains("&lt;A&amp;B&gt;"))
        assertTrue(svg.contains(">-3</text>"))
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceDocumentWriter.chart("Bad", table.copy(rows = listOf(listOf(JsonPrimitive("Missing value")))))
        }
    }

    private fun readZip(bytes: ByteArray): Map<String, String> = buildMap {
        ZipInputStream(bytes.inputStream()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                put(entry.name, input.readBytes().decodeToString())
                input.closeEntry()
            }
        }
    }
}
