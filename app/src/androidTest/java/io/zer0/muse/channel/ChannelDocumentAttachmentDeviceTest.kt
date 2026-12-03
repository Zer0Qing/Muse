package io.zer0.muse.channel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import io.zer0.muse.doc.DocumentParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile

@RunWith(AndroidJUnit4::class)
class ChannelDocumentAttachmentDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val parser = DocumentParser()
    private val created = mutableListOf<File>()

    @After
    fun cleanUp() {
        created.forEach { it.delete() }
    }

    @Test
    fun officeAndPdfDocumentsUseTheLocalChannelReader() = runBlocking {
        val sheet = excerpt(asset("table.xlsx"))
        assertTrue(sheet is ChannelAttachmentExcerpt.Text && sheet.content.contains("XLSX-TAIL"))

        val pdf = newFile(".pdf")
        PDFBoxResourceLoader.init(context)
        PDDocument().use { document ->
            for (index in 1..13) {
                val page = PDPage()
                document.addPage(page)
                PDPageContentStream(document, page).use {
                    it.beginText()
                    it.setFont(PDType1Font.HELVETICA, 12f)
                    it.newLineAtOffset(30f, 700f)
                    it.showText("PAGE-MARKER-$index.")
                    it.endText()
                }
            }
            document.save(pdf)
        }
        val result = excerpt(pdf)
        check(result is ChannelAttachmentExcerpt.Text)
        assertTrue(result.content.contains("PAGE-MARKER-12."))
        assertFalse(result.content.contains("PAGE-MARKER-13."))
        assertTrue(result.truncated)
        assertFalse(result.modelText().contains(pdf.absolutePath))
    }

    @Test
    fun scanParseFailureAndSourceLimitsHaveDistinctOutcomes() = runBlocking {
        val scanned = excerpt(asset("scanned-needs-ocr.pdf"))
        assertEquals(ChannelAttachmentExcerpt.Text("", truncated = false), scanned)
        assertEquals(ChannelAttachmentExcerpt.Unavailable, excerpt(asset("corrupt.pdf")))

        val tooLarge = newFile(".pdf")
        RandomAccessFile(tooLarge, "rw").use { it.setLength(DocumentParser.PDF_EXCERPT_MAX_SOURCE_BYTES + 1) }
        assertEquals(ChannelAttachmentExcerpt.Unavailable, excerpt(tooLarge))

        val outside = File.createTempFile("channel-document-test-", ".xlsx", context.cacheDir).also(created::add)
        asset("table.xlsx").copyTo(outside, overwrite = true)
        assertEquals(ChannelAttachmentExcerpt.Unavailable, excerpt(outside))
    }

    private suspend fun excerpt(file: File): ChannelAttachmentExcerpt =
        readChannelAttachmentForModel(context, parser, file.absolutePath)

    private fun newFile(suffix: String): File {
        val root = File(context.filesDir, CHANNEL_MEDIA_DIRECTORY).apply { mkdirs() }
        return File.createTempFile("channel-document-test-", suffix, root).also(created::add)
    }

    private fun asset(name: String): File = newFile(".${name.substringAfterLast('.')}").also { destination ->
        InstrumentationRegistry.getInstrumentation().context.assets.open("knowledge/r0-v1/parse/$name").use { input ->
            destination.outputStream().use { output -> input.copyTo(output) }
        }
    }
}
