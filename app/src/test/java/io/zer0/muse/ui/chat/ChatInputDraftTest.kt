package io.zer0.muse.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInputDraftTest {
    private val report = PendingDocument(
        name = "result.pdf",
        content = "附件已存入工作区：attachments/result.pdf（1 KB）",
        charCount = 0,
        mimeType = "application/pdf",
        sizeBytes = 1024L,
        workspacePath = "attachments/result.pdf",
        persistWithDraft = true,
    )

    @Test
    fun fileOnlyDraftRetainsItsOrderedAttachments() {
        val image = report.copy(name = "sample.jpg", workspacePath = "attachments/sample.jpg", mimeType = "image/jpeg")
        val draft = ChatInputDraft(documents = listOf(report, image))

        assertTrue(draft.hasContent)
        assertEquals(draft, ChatInputDraft.decode(draft.encode()))
        assertEquals(listOf(report.workspacePath, image.workspacePath), draft.documents.map { it.toAttachmentRef().workspacePath })
    }

    @Test
    fun legacyTextAndReservedPrefixRemainEditable() {
        val legacy = "旧草稿\n附件已存入工作区：attachments/result.pdf（1 KB）"
        assertEquals(legacy, ChatInputDraft.decode(legacy).text)

        val prefixedText = ChatInputDraft("\u001eMuseDraft:1\n{\"text\":\"user text\"}")
        assertEquals(prefixedText, ChatInputDraft.decode(prefixedText.encode()))
    }

    @Test
    fun restoredAttachmentDraftIsSuppressedAfterItsMessageWasSubmitted() {
        val draft = ChatInputDraft("summarize", listOf(report))
        val submitted = buildSendText(draft.text, listOf(report.content))
        assertFalse(draft.forRestore(listOf(submitted), null).hasContent)
        assertFalse(draft.forRestore(emptyList(), submitted).hasContent)
        assertEquals(draft, draft.forRestore(emptyList(), "other message"))
    }

    @Test
    fun draftCaptureExcludesTransientDocumentsAndClearsOriginalUris() {
        val shared = report.copy(uri = "content://external/document/1")
        val draft = ChatInputDraft.capture("notes", listOf(shared, report.copy(persistWithDraft = false)))
        assertEquals(listOf(report), draft.documents)
        assertEquals("notes", ChatInputDraft.capture("notes", emptyList()).encode())
    }
}
