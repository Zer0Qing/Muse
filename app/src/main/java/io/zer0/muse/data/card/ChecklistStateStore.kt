package io.zer0.muse.data.card

import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.data.AtomicFileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File

/** User-owned checklist progress. Model card data has no access to this directory. */
internal class ChecklistStateStore(filesDir: File) {
    private val directory = File(filesDir, DIRECTORY)
    private val serializer = SetSerializer(String.serializer())
    private val changed = MutableStateFlow(0L)

    fun observe(cardId: String): Flow<Set<String>?> = changed
        .map { read(cardId) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    // Read and patch the latest persisted set under one lock, even when two views are open.
    @Synchronized
    fun setChecked(cardId: String, itemId: String, checked: Boolean): Boolean {
        if (cardId.isBlank() || !StructuredCard.isItemId(itemId)) return false
        val previous = read(cardId) ?: return false
        val next = if (checked) previous + itemId else previous - itemId
        if (next == previous) return true
        if (next.size > MAX_CHECKED_IDS) return false
        return runCatching {
            AtomicFileStore.writeText(file(cardId), AppJson.encodeToString(serializer, next))
            changed.value += 1
            true
        }.onFailure { Logger.w(TAG, "Checklist progress write failed", it) }.getOrDefault(false)
    }

    internal fun read(cardId: String): Set<String>? = runCatching {
        val file = file(cardId)
        if (!file.exists()) emptySet() else AppJson.decodeFromString(serializer, file.readText())
    }.onFailure { Logger.w(TAG, "Checklist progress read failed", it) }.getOrNull()

    private fun file(cardId: String): File = File(directory, CardDataFiles.shardName(cardId))

    companion object {
        const val DIRECTORY = "card_check_state"
        private const val MAX_CHECKED_IDS = 512
        private const val TAG = "ChecklistStateStore"

        fun ownerId(cardId: String?, originMessageId: String?): String? =
            originMessageId?.takeIf { it.isNotBlank() } ?: cardId?.takeIf { it.isNotBlank() }
    }
}
