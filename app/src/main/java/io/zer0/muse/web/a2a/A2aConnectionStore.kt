package io.zer0.muse.web.a2a

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import io.zer0.common.AppJson
import io.zer0.common.Logger
import io.zer0.muse.data.SecureKeyCipher
import io.zer0.muse.data.SecureKeyStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException
import java.util.UUID

@Serializable
internal data class A2aConnection(
    val id: String,
    val signingScope: String,
    val name: String,
    val connectedAt: Long,
    val expiresAt: Long,
    val phoneTaskGrant: String? = null,
    val workflowResultGrant: String? = null,
    val workflowRunGrant: String? = null,
) {
    val shortId: String get() = id.take(8)

    fun grantFor(access: PhoneTaskAccess): String? = when (access) {
        PhoneTaskAccess.APP_LAUNCH -> phoneTaskGrant
        PhoneTaskAccess.WORKFLOW_RESULT -> workflowResultGrant
        PhoneTaskAccess.WORKFLOW_RUN -> workflowRunGrant
    }
}

internal class A2aConnectionStore(
    private val store: DataStore<Preferences>,
    private val now: () -> Long = System::currentTimeMillis,
    resultCipher: SecureKeyCipher = SecureKeyStore,
    resultDirectory: File? = null,
) {
    val phoneTasks = A2aPhoneTaskStore(store, ::activeConnection, now, resultCipher, resultDirectory?.let { A2aResultFiles(it, resultCipher) })

    @OptIn(ExperimentalCoroutinesApi::class)
    val connections: Flow<List<A2aConnection>> = store.data.transformLatest { preferences ->
        val records = readAll(preferences).sortedByDescending { it.connectedAt }
        while (true) {
            val time = now()
            val active = records.filter { it.expiresAt > time }
            emit(active)
            val nextExpiry = active.minOfOrNull { it.expiresAt } ?: break
            delay((nextExpiry - now()).coerceAtLeast(1L))
        }
    }

    suspend fun register(connection: A2aConnection): Boolean {
        var registered = false
        store.edit { preferences ->
            val time = now()
            val active = readAll(preferences).filter { it.signingScope == connection.signingScope && it.expiresAt > time }
            if (connection.expiresAt > time && active.size < MAX_ACTIVE_CONNECTIONS) {
                val retained = active.mapTo(mutableSetOf()) { it.id }
                for (entry in preferences.asMap().keys.toList()) {
                    if (phoneTasks.ownerOfKey(entry.name) !in retained) preferences.remove(entry)
                }
                preferences[key(connection.id)] = encode(connection)
                registered = true
            }
        }
        if (registered) phoneTasks.sweepResultFiles()
        return registered
    }

    suspend fun isActive(id: String, signingScope: String): Boolean {
        return getActive(id, signingScope) != null
    }

    suspend fun getActive(id: String, signingScope: String): A2aConnection? {
        val preferences = try {
            store.data.first()
        } catch (error: IOException) {
            Logger.w("A2aConnectionStore", "Unable to read connection authorization: ${error.javaClass.simpleName}")
            return null
        }
        return activeConnection(preferences, id, signingScope)
    }

    suspend fun setPhoneTaskAccess(
        id: String, signingScope: String, enabled: Boolean, access: PhoneTaskAccess = PhoneTaskAccess.APP_LAUNCH,
    ): Boolean {
        var changed = false
        store.edit { preferences ->
            val connection = activeConnection(preferences, id, signingScope) ?: return@edit
            val grant = if (enabled) connection.grantFor(access) ?: UUID.randomUUID().toString() else null
            if (grant == null) phoneTasks.withdrawAccess(preferences, id, now(), access)
            val updated = when (access) {
                PhoneTaskAccess.APP_LAUNCH -> connection.copy(phoneTaskGrant = grant)
                PhoneTaskAccess.WORKFLOW_RESULT -> connection.copy(workflowResultGrant = grant)
                PhoneTaskAccess.WORKFLOW_RUN -> connection.copy(workflowRunGrant = grant)
            }
            preferences[key(id)] = encode(updated)
            changed = true
        }
        if (changed && !enabled && access == PhoneTaskAccess.WORKFLOW_RESULT) phoneTasks.sweepResultFiles()
        return changed
    }

    suspend fun revoke(id: String) {
        store.edit { preferences ->
            for (entry in preferences.asMap().keys.toList()) {
                if (phoneTasks.ownerOfKey(entry.name) == id) preferences.remove(entry)
            }
        }
        phoneTasks.sweepResultFiles()
    }

    suspend fun revokeAll() {
        store.edit { it.clear() }
        phoneTasks.sweepResultFiles()
    }

    private fun activeConnection(preferences: Preferences, id: String, signingScope: String): A2aConnection? {
        val connection = preferences[key(id)]?.let(::decode) ?: return null
        return connection.takeIf { it.signingScope == signingScope && it.expiresAt > now() }
    }

    private fun readAll(preferences: Preferences): List<A2aConnection> = preferences.asMap().mapNotNull { (entry, value) ->
        if (phoneTasks.ownerOfKey(entry.name) != entry.name) return@mapNotNull null
        (value as? String)?.let(::decode)
    }

    private fun key(id: String) = stringPreferencesKey(id)

    private fun encode(connection: A2aConnection): String = AppJson.encodeToString(A2aConnection.serializer(), connection)

    private fun decode(raw: String): A2aConnection? = try {
        AppJson.decodeFromString(A2aConnection.serializer(), raw)
    } catch (invalid: SerializationException) {
        Logger.w("A2aConnectionStore", "Ignoring an invalid connection record: ${invalid.javaClass.simpleName}")
        null
    }

    companion object {
        private const val MAX_ACTIVE_CONNECTIONS = 32
        private val stores = mutableMapOf<File, A2aConnectionStore>()

        fun forApplication(context: Context): A2aConnectionStore {
            val file = File(context.applicationContext.noBackupFilesDir, "a2a-connections.preferences_pb")
            return synchronized(stores) {
                stores.getOrPut(file) {
                    A2aConnectionStore(
                        PreferenceDataStoreFactory.create(
                            corruptionHandler = ReplaceFileCorruptionHandler {
                                Logger.w("A2aConnectionStore", "Resetting an unreadable A2A connection list")
                                emptyPreferences()
                            },
                            produceFile = { file },
                        ),
                        resultDirectory = File(context.applicationContext.noBackupFilesDir, "a2a-result-files"),
                    )
                }
            }
        }
    }
}
