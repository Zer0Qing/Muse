package io.zer0.muse.workspace

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.common.ProcessWriteGate
import io.zer0.muse.data.AtomicFileStore
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
internal data class SafStageDocument(val uri: String, val name: String, val directory: Boolean)

internal interface SafStageAccess {
    fun canWrite(): Boolean
    fun children(parent: String): List<SafStageDocument>?
    fun delete(document: SafStageDocument): Boolean
}

internal class AndroidSafStageAccess(private val context: Context, private val tree: Uri) : SafStageAccess {
    override fun canWrite(): Boolean = context.contentResolver.persistedUriPermissions.any {
        it.uri == tree && it.isReadPermission && it.isWritePermission
    }

    override fun children(parent: String): List<SafStageDocument>? {
        val parentUri = Uri.parse(parent)
        if (parentUri.authority != tree.authority || DocumentsContract.getTreeDocumentId(parentUri) != DocumentsContract.getTreeDocumentId(tree)) {
            return null
        }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(parentUri, DocumentsContract.getDocumentId(parentUri))
        return context.contentResolver.query(children, COLUMNS, null, null, null)?.use { cursor ->
            if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) || cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) return null
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: return null
                    val name = cursor.getString(1) ?: return null
                    val mime = cursor.getString(2) ?: return null
                    val uri = DocumentsContract.buildDocumentUriUsingTree(parentUri, id).toString()
                    add(SafStageDocument(uri, name, mime == DocumentsContract.Document.MIME_TYPE_DIR))
                }
            }
        }
    }

    override fun delete(document: SafStageDocument): Boolean =
        DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(document.uri))

    private companion object {
        val COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
    }
}

internal class SafWorkspaceStages(
    private val records: File,
    private val active: MutableSet<File> = activeRecords,
) {
    @Serializable
    enum class Phase { WRITING, PUBLISHING, DISPOSABLE }

    @Serializable
    data class Entry(val tree: String, val parent: String, val document: SafStageDocument, val phase: Phase)

    class Handle internal constructor(val record: File, var entry: Entry)

    fun begin(tree: String, parent: String, document: SafStageDocument): Handle {
        val record = File(records, "${UUID.randomUUID()}.json")
        val entry = Entry(tree, parent, document, Phase.WRITING)
        check(active.add(record))
        try {
            persist(record, entry)
            return Handle(record, entry)
        } catch (error: Exception) {
            active.remove(record)
            throw error
        }
    }

    fun setPhase(handle: Handle, phase: Phase) {
        val next = handle.entry.copy(phase = phase)
        persist(handle.record, next)
        handle.entry = next
    }

    fun reclaim(handle: Handle, access: SafStageAccess): Boolean = reclaim(handle.record, handle.entry, access)

    fun release(handle: Handle) {
        active.remove(handle.record)
    }

    fun forget(handle: Handle) {
        if (!handle.record.delete() && handle.record.exists()) Logger.w(TAG, "已发布的系统目录记录未能清除")
    }

    fun recover(tree: String, access: SafStageAccess, checkActive: () -> Unit) {
        if (ProcessWriteGate.restoring) return
        val files = records.listFiles()?.filter { RECORD_NAME.matches(it.name) }.orEmpty()
        val generation = ProcessWriteGate.generation
        for (record in files) {
            checkActive()
            if (ProcessWriteGate.restoring || ProcessWriteGate.generation != generation) return
            if (!active.add(record)) continue
            try {
                if (record.length() !in 1L..MAX_RECORD_BYTES) continue
                val entry = AppJson.decodeFromString(Entry.serializer(), record.readText())
                if (entry.tree == tree) reclaim(record, entry, access)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logger.w(TAG, "保留暂时无法清理的系统目录暂存：${error.javaClass.simpleName}")
            } finally {
                active.remove(record)
            }
        }
    }

    private fun reclaim(record: File, entry: Entry, access: SafStageAccess): Boolean {
        if (entry.phase == Phase.PUBLISHING || ProcessWriteGate.restoring || !access.canWrite()) return false
        val generation = ProcessWriteGate.generation
        val children = access.children(entry.parent) ?: return false
        val expected = children.singleOrNull { it.uri == entry.document.uri }
        if (expected == null) {
            if (children.any { it.name == entry.document.name || it.uri == entry.document.uri }) return false
        } else {
            if (expected != entry.document || ProcessWriteGate.restoring || ProcessWriteGate.generation != generation || !access.canWrite()) {
                return false
            }
            if (!access.delete(expected)) return false
        }
        if (!record.delete() && record.exists()) Logger.w(TAG, "系统目录暂存已清理，记录留待下次核对")
        return true
    }

    private fun persist(file: File, entry: Entry) = AtomicFileStore.writeText(file, AppJson.encodeToString(Entry.serializer(), entry))

    private companion object {
        const val TAG = "SafWorkspaceStages"
        const val MAX_RECORD_BYTES = 32_768L
        val RECORD_NAME = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.json")
        val activeRecords = ConcurrentHashMap.newKeySet<File>()
    }
}
