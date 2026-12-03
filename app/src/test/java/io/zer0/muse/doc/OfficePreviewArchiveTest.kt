package io.zer0.muse.doc

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.zer0.common.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OfficePreviewArchiveTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val parser = DocumentParser()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun officePreviewExtractsWordSheetAndSlideTextFromLocalFiles() {
        val word = archive("word/document.xml" to "<document><body><p><t>Release notes</t></p></body></document>")
        val sheet = archive(
            "xl/sharedStrings.xml" to "<sst><si><t>January</t></si></sst>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row><c t=\"s\"><v>0</v></c></row></sheetData></worksheet>",
        )
        val slides = archive(
            "ppt/slides/slide2.xml" to "<sld><p><t>Agenda</t></p></sld>",
            "ppt/slides/slide10.xml" to "<sld><p><t>Summary</t></p></sld>",
        )

        assertEquals("Release notes", preview(word, OfficePreviewFormat.WORD).getOrNull())
        assertTrue(preview(sheet, OfficePreviewFormat.SHEET).getOrNull().orEmpty().contains("January"))
        val slideText = preview(slides, OfficePreviewFormat.SLIDES).getOrNull().orEmpty()
        assertTrue(slideText.contains("Agenda") && slideText.indexOf("Summary") > slideText.indexOf("Agenda"))
    }

    @Test
    fun archiveWithoutTheRequestedDocumentPartFails() {
        val file = archive("notes.txt" to "Unrelated file")
        assertTrue(preview(file, OfficePreviewFormat.WORD) is Result.Error)
    }

    @Test
    fun officePreviewRejectsDocumentTypeDeclarationsInSelectedParts() {
        val file = archive(
            "word/document.xml" to """<!DOCTYPE document [<!ENTITY embedded "unexpected">]>
                <document><body><p><t>&embedded;</t></p></body></document>
            """.trimIndent(),
        )
        assertTrue(preview(file, OfficePreviewFormat.WORD) is Result.Error)
    }

    @Test
    fun selectedPartsShareOneByteBudgetAndUnusedPartsDoNotConsumeIt() {
        val file = archive("media/picture.bin" to "unused", "document.xml" to "one", "sheet.xml" to "two")
        ZipFile(file).use { zip ->
            val parts = OfficePreviewArchive(zip, checkActive = {}, bytesLeft = 5)
            assertEquals("one", parts.read("document.xml"))
            assertThrows(IOException::class.java) { parts.read("sheet.xml") }
        }
    }

    private fun preview(file: File, format: OfficePreviewFormat): Result<String> =
        parser.parseOfficePreview(Uri.fromFile(file), format, context) {}

    private fun archive(vararg parts: Pair<String, String>): File {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream()).use { stream ->
            parts.forEach { (name, content) ->
                stream.putNextEntry(ZipEntry(name))
                stream.write(content.encodeToByteArray())
                stream.closeEntry()
            }
        }
        return file
    }
}
