package io.zer0.muse.mcp

import com.sun.net.httpserver.HttpServer
import io.zer0.common.AppJson
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * SSE 断开保护测试。
 *
 * 重点覆盖真实崩溃路径:监听器关闭 endpoint channel 后,等待方应得到 null,
 * 而不是抛 ClosedReceiveChannelException。
 */
class McpClientSseGuardTest {

    @Test
    fun `closed endpoint channel returns null`() = runTest {
        val channel = Channel<String>(Channel.CONFLATED)
        channel.close()

        assertNull(awaitSseEndpoint(channel, timeoutMs = 1_000L))
    }

    @Test
    fun `endpoint event is returned`() = runTest {
        val channel = Channel<String>(Channel.CONFLATED)
        channel.trySend("endpoint")

        assertEquals("endpoint", awaitSseEndpoint(channel, timeoutMs = 1_000L))
        channel.close()
    }

    @Test
    fun `a failed handshake and a later disconnect each schedule only one replacement stream`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        val streamCount = AtomicInteger()
        val initializeCount = AtomicInteger()
        val dropFirstConnection = CountDownLatch(1)
        val stopServer = CountDownLatch(1)
        val recovered = Channel<Unit>(capacity = 2)
        server.executor = executor
        server.createContext("/sse") { exchange ->
            exchange.use {
                val stream = streamCount.incrementAndGet()
                if (stream == 1) {
                    exchange.sendResponseHeaders(503, -1)
                    return@createContext
                }
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write("event: endpoint\ndata: /messages\n\n".toByteArray())
                exchange.responseBody.flush()
                val release = if (stream == 2) dropFirstConnection else stopServer
                release.await(15, TimeUnit.SECONDS)
            }
        }
        server.createContext("/messages") { exchange ->
            exchange.use {
                val request = AppJson.parseToJsonElement(exchange.requestBody.bufferedReader().readText()).jsonObject
                if (request["method"]?.jsonPrimitive?.content == "initialize") {
                    initializeCount.incrementAndGet()
                    val id = request["id"]?.jsonPrimitive?.content
                    val body = """{"jsonrpc":"2.0","id":$id,"result":{"capabilities":{}}}""".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.write(body)
                } else {
                    exchange.sendResponseHeaders(202, -1)
                }
            }
        }
        server.start()
        val client = McpClient(
            McpServerConfig(
                id = "sse-recovery",
                name = "SSE Recovery",
                url = "http://127.0.0.1:${server.address.port}/sse",
                transportType = McpTransportType.SSE,
                reconnectBaseMs = 40,
            ),
        )
        client.onReconnected = { recovered.trySend(Unit) }
        try {
            client.start()
            withTimeout(5_000) { recovered.receive() }
            delay(350)
            assertEquals(2, streamCount.get())
            assertEquals(1, initializeCount.get())

            dropFirstConnection.countDown()
            withTimeout(5_000) { recovered.receive() }
            delay(350)
            assertEquals(3, streamCount.get())
            assertEquals(2, initializeCount.get())
            assertEquals(McpConnectionState.CONNECTED, client.state.first())

            client.close()
            stopServer.countDown()
            delay(150)
            assertEquals(3, streamCount.get())
            assertEquals(McpConnectionState.DISCONNECTED, client.state.value)
        } finally {
            client.close()
            dropFirstConnection.countDown()
            stopServer.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
