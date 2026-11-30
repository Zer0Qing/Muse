package io.zer0.muse.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CoordinatedSettingsStoreTest {
    @Test
    fun concurrentWriterWaitsUntilRecoveryFinishes() = runTest {
        val key = intPreferencesKey("value")
        val raw = FakeDataStore()
        val store = CoordinatedSettingsStore(raw)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val restore = async {
            store.withExclusiveWrites {
                store.updateData { it.toMutablePreferences().apply { this[key] = 1 } }
                started.complete(Unit)
                release.await()
                store.updateData { it.toMutablePreferences().apply { this[key] = 2 } }
            }
        }
        started.await()
        val writer = async { store.updateData { it.toMutablePreferences().apply { this[key] = 3 } } }
        runCurrent()
        assertFalse(writer.isCompleted)
        assertEquals(1, raw.data.first()[key])

        release.complete(Unit)
        restore.await()
        writer.await()
        assertEquals(3, raw.data.first()[key])
    }

    @Test
    fun failedRecoveryReleasesWaitingWriter() = runTest {
        val key = intPreferencesKey("value")
        val store = CoordinatedSettingsStore(FakeDataStore())
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val restore = async {
            runCatching {
                store.withExclusiveWrites {
                    started.complete(Unit)
                    release.await()
                    error("restore failed")
                }
            }
        }
        started.await()
        val writer = async { store.updateData { it.toMutablePreferences().apply { this[key] = 4 } } }
        runCurrent()
        assertFalse(writer.isCompleted)

        release.complete(Unit)
        restore.await()
        writer.await()
        assertEquals(4, store.data.first()[key])
    }

    private class FakeDataStore : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(data.value)
            data.value = updated
            return updated
        }
    }
}
