package io.zer0.muse.workspace

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** M01 行为验证：执行生产写入状态机并注入发布失败、超限、追加模式与流式大文件。 */
class SafWriteCoordinatorTest {

    private class FakeBackend(
        initial: Map<String, ByteArray> = emptyMap(),
        var failPublish: Boolean = false,
        var waUnsupported: Boolean = false,
        var failWaMidWrite: Boolean = false,
        var failReadOnAppend: Boolean = false,
        var failStageWrite: IOException? = null,
    ) : SafWriteBackend {
        private var nextId = 0
        private val docs = LinkedHashMap<String, ByteArray>()
        private val names = LinkedHashMap<String, String>()
        val retainedOriginals = mutableMapOf<String, ByteArray>()
        val documentCount: Int get() = docs.size

        init {
            initial.forEach { (name, bytes) ->
                val id = "doc-${nextId++}"
                docs[id] = bytes
                names[name] = id
            }
        }

        override fun openRead(documentId: String): InputStream {
            if (failReadOnAppend) throw IOException("read failed")
            return ByteArrayInputStream(docs[documentId] ?: throw IOException("missing"))
        }

        override fun openWrite(documentId: String, mode: String): OutputStream {
            if (mode == "wa" && waUnsupported) throw UnsupportedModeException()
            if (mode == "wt") failStageWrite?.let { throw it }
            return object : ByteArrayOutputStream() {
                override fun close() {
                    val bytes = toByteArray()
                    if (mode == "wa") {
                        if (failWaMidWrite) throw IOException("mid-write")
                        docs[documentId] = (docs[documentId] ?: ByteArray(0)) + bytes
                    } else {
                        docs[documentId] = bytes
                    }
                }
            }
        }

        override fun createDocument(name: String): String {
            val id = "doc-${nextId++}"
            docs[id] = ByteArray(0)
            return id
        }

        override fun publish(stagingId: String, targetName: String): SafWriteBackend.PublishResult {
            val retainedId = names[targetName]
            val retainedName = if (retainedId != null && docs[retainedId]?.isNotEmpty() == true) {
                "$targetName.muse-original-${nextId++}".also { retainedOriginals[it] = docs[retainedId]!! }
            } else {
                null
            }
            if (failPublish) return SafWriteBackend.PublishResult.Failed(retainedName, stagingId)
            val targetId = retainedId ?: "doc-${nextId++}"
            docs[targetId] = docs[stagingId] ?: ByteArray(0)
            names[targetName] = targetId
            return SafWriteBackend.PublishResult.Published(stagingId)
        }

        override fun delete(documentId: String): Boolean {
            val name = names.entries.firstOrNull { it.value == documentId }?.key
            if (name != null) names.remove(name)
            return docs.remove(documentId) != null
        }

        override fun find(name: String): String? = names[name]

        fun bytes(name: String): ByteArray? = names[name]?.let { docs[it] }

        /** 发布失败时返回的实际旧件名必须出现在错误提示里。 */
        fun failPublishWithNamedRetention() {
            failPublish = true
        }
    }

    @Test
    fun `failed publish reports the actual retained original path`() {
        val backend = FakeBackend(initial = mapOf("note.txt" to "old".toByteArray()))
        backend.failPublishWithNamedRetention()

        try {
            SafWriteCoordinator(backend).writeStream("note.txt", ByteArrayInputStream("new".toByteArray()), 100)
            fail("publish failure must be reported")
        } catch (error: WorkspaceIoException) {
            val retainedName = backend.retainedOriginals.keys.single()
            assertTrue("错误必须给出实际旧件名: ${error.message}", error.message.orEmpty().contains(retainedName))
        }

        assertArrayEquals("目标本体从未被截断", "old".toByteArray(), backend.bytes("note.txt"))
    }

    @Test
    fun `oversize input never touches the existing document`() {
        val backend = FakeBackend(initial = mapOf("note.txt" to "old".toByteArray()))

        try {
            SafWriteCoordinator(backend).writeStream("note.txt", ByteArrayInputStream("toolong".toByteArray()), 3)
            fail("oversize input must be rejected")
        } catch (_: WorkspaceIoException) {
        }

        assertArrayEquals("超限不得截断原件", "old".toByteArray(), backend.bytes("note.txt"))
        assertTrue(backend.retainedOriginals.isEmpty())
    }

    @Test
    fun `system directory no space keeps the original and permits retry`() {
        val backend = FakeBackend(initial = mapOf("note.txt" to "old".toByteArray()))
        val coordinator = SafWriteCoordinator(backend)
        backend.failStageWrite = IOException("EDQUOT")

        val failure = runCatching {
            coordinator.writeStream("note.txt", "new".byteInputStream(), 100)
        }.exceptionOrNull()

        assertEquals(WORKSPACE_STORAGE_FULL, failure?.message)
        assertEquals(1, backend.documentCount)
        assertArrayEquals("old".toByteArray(), backend.bytes("note.txt"))
        backend.failStageWrite = null
        assertEquals(3L, coordinator.writeStream("note.txt", "new".byteInputStream(), 100))
        assertArrayEquals("new".toByteArray(), backend.bytes("note.txt"))
    }

    @Test
    fun `cancellation removes staging and is delivered as cancellation`() {
        val backend = FakeBackend(initial = mapOf("note.txt" to "old".toByteArray()))
        val source = object : InputStream() {
            override fun read(): Int = throw CancellationException("cancelled")
        }

        val failure = runCatching { SafWriteCoordinator(backend).writeStream("note.txt", source, 100) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals(1, backend.documentCount)
        assertArrayEquals("old".toByteArray(), backend.bytes("note.txt"))
    }

    @Test
    fun `append is streamed and preserves old bytes when wa is unsupported`() {
        val backend = FakeBackend(initial = mapOf("note.txt" to "old".toByteArray()), waUnsupported = true)

        SafWriteCoordinator(backend).append("note.txt", "!".toByteArray())

        assertArrayEquals("old!".toByteArray(), backend.bytes("note.txt"))
    }

    @Test
    fun `mid-write append error is distinguished from unsupported mode`() {
        val backend = FakeBackend(initial = mapOf("note.txt" to "old".toByteArray()), failWaMidWrite = true)

        try {
            SafWriteCoordinator(backend).append("note.txt", "!".toByteArray())
            fail("mid-write error must be reported")
        } catch (error: WorkspaceIoException) {
            assertTrue(
                "追加中途错误必须说明原件状态: ${error.message}",
                error.message.orEmpty().contains("原件可能已变化") ||
                    error.message.orEmpty().contains("追加打开失败"),
            )
        }

        assertEquals(0, backend.retainedOriginals.size)
    }

    @Test
    fun `large stream is copied incrementally without materializing the whole input`() {
        val chunk = ByteArray(64 * 1024) { (it % 251).toByte() }
        val total = 8L * 1024 * 1024 // 8 MiB fixture represents the 256 MiB contract without test memory blowup
        var produced = 0L
        val source = object : InputStream() {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (produced >= total) return -1
                val count = minOf(len, chunk.size, (total - produced).toInt())
                System.arraycopy(chunk, 0, b, off, count)
                produced += count
                return count
            }
            override fun read(): Int = chunk[(produced++ % chunk.size).toInt()].toInt()
        }
        val sinkCounts = mutableListOf<Int>()
        val backend = object : SafWriteBackend {
            override fun openRead(documentId: String): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun openWrite(documentId: String, mode: String): OutputStream = object : OutputStream() {
                override fun write(byte: Int) {}
                override fun write(b: ByteArray, off: Int, len: Int) { sinkCounts += len }
            }
            override fun createDocument(name: String): String = "staging"
            override fun publish(stagingId: String, targetName: String): SafWriteBackend.PublishResult =
                SafWriteBackend.PublishResult.Published(stagingId)
            override fun delete(documentId: String): Boolean = true
            override fun find(name: String): String? = null
        }

        val written = SafWriteCoordinator(backend).writeStream("big.bin", source, total)

        assertEquals(total, written)
        assertTrue("必须以固定缓冲多次流写", sinkCounts.size > 1 && sinkCounts.all { it <= 64 * 1024 })
    }
}
