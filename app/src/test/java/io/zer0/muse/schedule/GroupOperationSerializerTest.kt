package io.zer0.muse.schedule

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** M05 行为验证：同群删除/提交串行，其他群不互相阻塞。 */
class GroupOperationSerializerTest {

    @Test
    fun `same chat operations wait for the slow job to finish`() = runBlocking {
        val serializer = GroupOperationSerializer()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()

        val first = launch {
            serializer.runExclusive("g1") {
                firstEntered.complete(Unit)
                releaseFirst.await()
                order += "first-done"
            }
        }
        firstEntered.await()
        val second = async {
            serializer.runExclusive("g1") { order += "second" }
        }

        assertTrue("第二操作必须等待第一操作释放锁", !second.isCompleted)
        releaseFirst.complete(Unit)
        first.join()
        second.await()
        assertEquals(listOf("first-done", "second"), order)
    }

    @Test
    fun `different chats run concurrently`() = runBlocking {
        val serializer = GroupOperationSerializer()
        val gate = CompletableDeferred<Unit>()
        val otherDone = CompletableDeferred<Unit>()

        val first = launch { serializer.runExclusive("a") { gate.await() } }
        val second = launch { serializer.runExclusive("b") { otherDone.complete(Unit) } }

        otherDone.await()
        assertTrue("其他会话不能被同群锁阻塞", true)
        gate.complete(Unit)
        first.join()
        second.join()
    }
}
