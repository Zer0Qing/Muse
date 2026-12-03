package io.zer0.muse.runtime

import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/** M08 行为验证：离线形状校验与连接时解析校验执行生产防御函数。 */
class GuardedHttpConnectorTest {

    @Test
    fun `offline shape check rejects plain http and local names`() {
        assertThrows(GuardedHttpConnector.RejectedUrlException::class.java) {
            GuardedHttpConnector.checkShape("http://example.com/rootfs.tar.gz")
        }
        assertThrows(GuardedHttpConnector.RejectedUrlException::class.java) {
            GuardedHttpConnector.checkShape("https://localhost/rootfs.tar.gz")
        }
        GuardedHttpConnector.checkShape("https://github.com/Zer0Qing/Muse/releases/download/r1/rootfs.tar.gz")
    }

    @Test
    fun `all addresses from the injected dns batch are checked`() {
        val original = GuardedHttpConnector.addressResolver
        try {
            GuardedHttpConnector.addressResolver = GuardedHttpConnector.AddressResolver {
                listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("127.0.0.1"))
            }
            assertThrows(GuardedHttpConnector.RejectedUrlException::class.java) {
                GuardedHttpConnector.checkResolvedHost("https://mirror.example/rootfs.tar.gz", "mirror.example")
            }
        } finally {
            GuardedHttpConnector.addressResolver = original
        }
    }

    @Test
    fun `resolved check rejects a loopback connection even when shape is valid`() {
        val connection = URL("http://127.0.0.1:1/rootfs.tar.gz").openConnection() as HttpURLConnection
        assertThrows(GuardedHttpConnector.RejectedUrlException::class.java) {
            GuardedHttpConnector.checkResolved("https://example.com/rootfs.tar.gz", connection)
        }
        connection.disconnect()
    }
}
