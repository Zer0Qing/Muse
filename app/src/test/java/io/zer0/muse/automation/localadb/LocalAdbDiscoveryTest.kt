package io.zer0.muse.automation.localadb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LocalAdbDiscoveryTest {
    @Test
    fun discoveryFailureIsReportedAndListenerIsReleased() = runBlocking {
        val context = mockk<Context>()
        val manager = mockk<NsdManager>(relaxed = true)
        every { context.getSystemService(NsdManager::class.java) } returns manager
        every { manager.discoverServices(any<String>(), any<Int>(), any<NsdManager.DiscoveryListener>()) } answers {
            thirdArg<NsdManager.DiscoveryListener>().onStartDiscoveryFailed("_adb-tls-connect._tcp.", 3)
        }
        assertEquals(LocalAdbDiscovery.Result.Failed, LocalAdbDiscovery.find(context))
        verify(exactly = 1) { manager.stopServiceDiscovery(any()) }
    }

    @Suppress("DEPRECATION")
    @Test
    fun onlyAResolvedServiceOnThisDeviceSuppliesThePort() = runBlocking {
        val context = mockk<Context>()
        val manager = mockk<NsdManager>(relaxed = true)
        every { context.getSystemService(NsdManager::class.java) } returns manager
        val remote = NsdServiceInfo().apply { serviceName = "other"; port = 4444; host = InetAddress.getByName("192.0.2.1") }
        val local = NsdServiceInfo().apply { serviceName = "self"; port = 37123; host = InetAddress.getLoopbackAddress() }
        every { manager.discoverServices(any<String>(), any<Int>(), any<NsdManager.DiscoveryListener>()) } answers {
            thirdArg<NsdManager.DiscoveryListener>().onServiceFound(remote)
            thirdArg<NsdManager.DiscoveryListener>().onServiceFound(local)
        }
        every { manager.resolveService(any(), any<NsdManager.ResolveListener>()) } answers {
            secondArg<NsdManager.ResolveListener>().onServiceResolved(firstArg())
        }
        assertEquals(LocalAdbDiscovery.Result.Found(37123), LocalAdbDiscovery.find(context))
        verify(exactly = 1) { manager.stopServiceDiscovery(any()) }
    }
}
