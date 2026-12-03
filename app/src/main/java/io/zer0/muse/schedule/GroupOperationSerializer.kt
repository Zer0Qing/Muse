package io.zer0.muse.schedule

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 同群操作串行器。删除和慢取消的提交共用一把锁，其他群互不阻塞。
 */
internal class GroupOperationSerializer {
    private val locks = mutableMapOf<String, Mutex>()

    suspend fun <T> runExclusive(chatId: String, block: suspend () -> T): T {
        val mutex = synchronized(locks) { locks.getOrPut(chatId) { Mutex() } }
        return mutex.withLock { block() }
    }
}
