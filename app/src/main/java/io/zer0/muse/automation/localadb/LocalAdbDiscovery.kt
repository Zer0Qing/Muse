package io.zer0.muse.automation.localadb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import io.zer0.common.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.net.NetworkInterface

internal object LocalAdbDiscovery {
    sealed interface Result {
        data class Found(val port: Int) : Result
        data object NotFound : Result
        data object Failed : Result
    }

    @Suppress("DEPRECATION")
    suspend fun find(context: Context): Result {
        val manager = context.getSystemService(NsdManager::class.java) ?: return Result.Failed
        val candidates = Channel<NsdServiceInfo>(32)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) { candidates.trySend(service) }
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                candidates.close(IllegalStateException("Discovery failed ($code)"))
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) {
                Logger.w("LocalAdbDiscovery", "Discovery cleanup failed ($code)")
            }
        }
        return try {
            val localAddresses = NetworkInterface.getNetworkInterfaces().asSequence()
                .flatMap { it.inetAddresses.asSequence() }.toSet()
            manager.discoverServices("_adb-tls-connect._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            withTimeoutOrNull(8_000L) {
                for (candidate in candidates) {
                    val answer = CompletableDeferred<NsdServiceInfo?>()
                    manager.resolveService(candidate, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(service: NsdServiceInfo, code: Int) { answer.complete(null) }
                        override fun onServiceResolved(service: NsdServiceInfo) { answer.complete(service) }
                    })
                    val service = withTimeoutOrNull(1_500L) { answer.await() } ?: continue
                    if ((service.host?.isLoopbackAddress == true || service.host in localAddresses) && LocalWirelessDebugging.validPort(service.port)) {
                        return@withTimeoutOrNull Result.Found(service.port)
                    }
                }
                Result.NotFound
            } ?: Result.NotFound
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Logger.w("LocalAdbDiscovery", "Local debugging discovery failed", error)
            Result.Failed
        } finally {
            candidates.close()
            runCatching { manager.stopServiceDiscovery(listener) }
                .onFailure { Logger.w("LocalAdbDiscovery", "Could not stop discovery", it) }
        }
    }
}
