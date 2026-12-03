package io.zer0.muse.data.artifact

import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.text.StaticLayout
import android.text.TextPaint
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

internal enum class WorkspaceDocumentFormat(val extension: String, val mimeType: String) {
    PDF("pdf", "application/pdf"),
    WORD("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    SHEET("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    CHART("svg", "image/svg+xml"),
    ;

    companion object {
        fun fromPath(path: String): WorkspaceDocumentFormat? =
            entries.firstOrNull { it.extension == path.substringAfterLast('.', "").lowercase(Locale.ROOT) }
    }
}

@Serializable
internal data class WorkspaceDocumentTable(val columns: List<String>, val rows: List<List<JsonPrimitive>>) {
    fun validate() {
        require(columns.isNotEmpty() && columns.size <= 64 && rows.size <= 1000) { "表格最多 64 列、1000 行" }
        require(rows.all { it.size == columns.size }) { "每行的单元格数量必须与表头一致" }
    }
}

internal object WorkspaceDocumentWriter {
    private const val OFFICE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val PACKAGE = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val SHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842
    private const val MARGIN = 48
    private const val MAX_PAGES = 100

    fun pdf(title: String, text: String, checkActive: () -> Unit): ByteArray {
        val body = "$title\n\n$text"
        val paint = TextPaint().apply {
            color = Color.BLACK
            textSize = 12f
            isAntiAlias = true
        }
        val width = PAGE_WIDTH - MARGIN * 2
        val height = PAGE_HEIGHT - MARGIN * 2
        val layout = StaticLayout.Builder.obtain(body, 0, body.length, paint, width).setLineSpacing(3f, 1f).build()
        val document = PdfDocument()
        try {
            var line = 0
            var pageNumber = 0
            while (line < layout.lineCount) {
                checkActive()
                require(pageNumber < MAX_PAGES) { "文档超过 100 页，请拆分后生成" }
                val top = layout.getLineTop(line)
                var end = line + 1
                while (end < layout.lineCount && layout.getLineBottom(end) - top <= height) end++
                val bottom = layout.getLineBottom(end - 1)
                val page = document.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, ++pageNumber).create())
                try {
                    page.canvas.translate(MARGIN.toFloat(), MARGIN.toFloat())
                    page.canvas.clipRect(0f, 0f, width.toFloat(), minOf(height, bottom - top).toFloat())
                    page.canvas.translate(0f, -top.toFloat())
                    layout.draw(page.canvas)
                } finally {
                    document.finishPage(page)
                }
                line = end
            }
            return ByteArrayOutputStream().also(document::writeTo).toByteArray()
        } finally {
            document.close()
        }
    }

    fun docx(title: String, text: String): ByteArray {
        val document = buildString {
            append(XML).append("<w:document xmlns:w=\"$WORD_NS\"><w:body>")
            sequenceOf(title).plus(text.lineSequence()).forEach { line ->
                append("<w:p><w:r><w:t xml:space=\"preserve\">")
                append(xml(line))
                append("</w:t></w:r></w:p>")
            }
            append("</w:body></w:document>")
        }
        return officeZip(
            main = "word/document.xml",
            types = mapOf("word/document.xml" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"),
            files = mapOf("word/document.xml" to document),
        )
    }

    fun xlsx(table: WorkspaceDocumentTable): ByteArray {
        table.validate()
        val worksheet = buildString {
            append(XML).append("<worksheet xmlns=\"$SHEET_NS\"><sheetData>")
            val rows = sequenceOf(table.columns.map { JsonPrimitive(it) }).plus(table.rows.asSequence())
            rows.forEachIndexed { rowIndex, row ->
                val rowNumber = rowIndex + 1
                append("<row r=\"$rowNumber\">")
                row.forEachIndexed { columnIndex, cell ->
                    if (cell !== JsonNull) appendCell(columnName(columnIndex) + rowNumber, cell)
                }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }
        val workbook = "$XML<workbook xmlns=\"$SHEET_NS\" xmlns:r=\"$OFFICE\">" +
            "<sheets><sheet name=\"Sheet1\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"
        return officeZip(
            main = "xl/workbook.xml",
            types = mapOf(
                "xl/workbook.xml" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml",
                "xl/worksheets/sheet1.xml" to "application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml",
            ),
            files = mapOf(
                "xl/workbook.xml" to workbook,
                "xl/_rels/workbook.xml.rels" to relationship("worksheet", "worksheets/sheet1.xml"),
                "xl/worksheets/sheet1.xml" to worksheet,
            ),
        )
    }

    fun chart(title: String, table: WorkspaceDocumentTable): ByteArray {
        table.validate()
        require(table.columns.size == 2 && table.rows.size in 1..30) { "条形图需要名称、数值两列，支持 1 至 30 行" }
        val values = table.rows.map { row ->
            row[1].doubleOrNull?.takeIf(Double::isFinite) ?: throw IllegalArgumentException("图表第二列必须为有限数值")
        }
        val magnitude = values.maxOf { abs(it) }.takeIf { it > 0.0 } ?: 1.0
        val scaled = values.map { it / magnitude }
        val min = minOf(0.0, scaled.min())
        val max = maxOf(0.0, scaled.max())
        val plotWidth = 480
        val left = 220
        val span = (max - min).takeIf { it > 0.0 } ?: 1.0
        val baseline = left - min * plotWidth / span
        val height = 92 + 36 * values.size
        return buildString {
            append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"900\" height=\"$height\" viewBox=\"0 0 900 $height\">")
            append("<title>${xml(title)}</title>")
            append("<rect width=\"100%\" height=\"100%\" fill=\"white\"/><g font-family=\"sans-serif\" fill=\"#17212b\">")
            append("<text x=\"24\" y=\"35\" font-size=\"23\">${xml(title.take(64))}</text>")
            append("<text x=\"24\" y=\"56\" font-size=\"12\">${xml(table.columns[0].take(14))}</text>")
            append("<text x=\"720\" y=\"56\" font-size=\"12\">${xml(table.columns[1].take(16))}</text>")
            append("<line x1=\"$baseline\" x2=\"$baseline\" y1=\"58\" y2=\"${height - 18}\" stroke=\"#63788a\"/>")
            table.rows.forEachIndexed { index, row ->
                val y = 68 + index * 36
                val endX = baseline + scaled[index] * plotWidth / span
                append("<g><title>${xml(row[0].content)} · ${xml(row[1].content)}</title>")
                append("<text x=\"24\" y=\"${y + 15}\" font-size=\"15\">${xml(row[0].content.take(12))}</text>")
                if (endX != baseline) {
                    append("<rect x=\"${minOf(endX, baseline)}\" y=\"$y\" width=\"${abs(endX - baseline)}\" height=\"20\" fill=\"#25669c\"/>")
                }
                append("<text x=\"720\" y=\"${y + 15}\" font-size=\"15\">${xml(row[1].content.take(22))}</text>")
                append("</g>")
            }
            append("</g></svg>")
        }.encodeToByteArray()
    }

    private fun StringBuilder.appendCell(address: String, cell: JsonPrimitive) {
        when {
            cell.isString -> append("<c r=\"$address\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${xml(cell.content)}</t></is></c>")
            cell.booleanOrNull != null -> append("<c r=\"$address\" t=\"b\"><v>${if (cell.booleanOrNull == true) 1 else 0}</v></c>")
            cell.doubleOrNull?.isFinite() == true -> append("<c r=\"$address\"><v>${xml(cell.content)}</v></c>")
            else -> throw IllegalArgumentException("表格单元格仅支持文字、有限数值、布尔值和空值")
        }
    }

    private fun columnName(index: Int): String =
        if (index < 26) ('A' + index).toString() else "${'A' + index / 26 - 1}${'A' + index % 26}"

    private fun officeZip(main: String, types: Map<String, String>, files: Map<String, String>): ByteArray {
        val contentTypes = buildString {
            append(XML).append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">")
            append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
            append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>")
            types.forEach { (part, type) -> append("<Override PartName=\"/$part\" ContentType=\"$type\"/>") }
            append("</Types>")
        }
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            val parts = mapOf("[Content_Types].xml" to contentTypes, "_rels/.rels" to relationship("officeDocument", main)) + files
            parts.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.encodeToByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun relationship(type: String, target: String) =
        "$XML<Relationships xmlns=\"$PACKAGE\"><Relationship Id=\"rId1\" Type=\"$OFFICE/$type\" Target=\"$target\"/></Relationships>"

    private fun xml(text: String): String = buildString {
        text.codePoints().forEach { codePoint ->
            when (codePoint) {
                '&'.code -> append("&amp;")
                '<'.code -> append("&lt;")
                '>'.code -> append("&gt;")
                else -> {
                    if (codePoint in 0x20..0xD7FF || codePoint in 0xE000..0xFFFD ||
                        codePoint in 0x10000..0x10FFFF || codePoint == 9 || codePoint == 10 || codePoint == 13
                    ) {
                        appendCodePoint(codePoint)
                    }
                }
            }
        }
    }
}
