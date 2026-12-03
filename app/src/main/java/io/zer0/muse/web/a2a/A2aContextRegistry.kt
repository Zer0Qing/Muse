package io.zer0.muse.web.a2a

/**
 * Bounded LRU mapping from protocol context ids to handler-owned Agent sessions.
 *
 * A2A is authenticated but a remote client can still request many fresh contexts; bounding this map
 * lets the caller delete the evicted hidden session instead of accumulating unlisted database rows.
 */
internal class A2aContextRegistry(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val contexts = LinkedHashMap<String, String>(16, 0.75f, true)
    private val expired = LinkedHashSet<String>()
    private val serviceOwned = HashSet<String>()

    val size: Int
        get() = synchronized(contexts) { contexts.size }

    fun get(contextId: String): String? = synchronized(contexts) { contexts[contextId] }

    /** Inserts/refreshes a context. Returns the evicted session id, if the LRU bound was exceeded. */
    fun put(contextId: String, sessionId: String): String? = synchronized(contexts) {
        contexts[contextId] = sessionId
        if (contexts.size <= maxEntries) {
            null
        } else {
            val eldestKey = contexts.keys.first()
            val evictedSession = contexts.remove(eldestKey)
            expired.add(eldestKey)
            evictedSession
        }
    }

    /** 被容量淘汰的上下文必须给客户端明确过期反馈，不能再静默建空会话。 */
    fun isExpired(contextId: String): Boolean = synchronized(contexts) { contextId in expired }

    /** 服务生成的 context 可辨识其生命周期；调用方自选 id 不进入该集合。 */
    fun markServiceOwned(contextId: String) = synchronized(contexts) { serviceOwned.add(contextId) }

    fun isServiceOwned(contextId: String): Boolean = synchronized(contexts) { contextId in serviceOwned }

    fun remove(contextId: String, expectedSessionId: String): Boolean = synchronized(contexts) {
        if (contexts[contextId] != expectedSessionId) return@synchronized false
        contexts.remove(contextId)
        true
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 64
    }
}
