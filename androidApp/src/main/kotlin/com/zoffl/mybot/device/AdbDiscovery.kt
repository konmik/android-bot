package com.zoffl.mybot.device

import android.content.Context
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.map
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.NetworkInterface
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import android.net.Network

object AdbDiscovery {
    data class Endpoint(val identity: String, val port: Int)

    fun endpoints(context: Context, type: String): Flow<Result<List<Endpoint>, String>> = callbackFlow {
        val manager = context.getSystemService(NsdManager::class.java)
        val lock = Any()
        var active = true
        val endpoints = linkedMapOf<String, Endpoint>()
        val callbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
        fun publish() { trySend(Result.Success(endpoints.values.toList())) }
        fun failed(message: String) { trySend(Result.Failure(message)); close() }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) { failed("Wireless debugging discovery failed ($code).") }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo): Unit = synchronized(lock) {
                if (!active || callbacks.containsKey(info.serviceName)) return@synchronized
                val identity = info.serviceName
                val callback = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(code: Int) = synchronized(lock) {
                        if (!active || callbacks[identity] !== this) return@synchronized
                        callbacks.remove(identity)
                        endpoints.remove(identity)
                        publish()
                    }
                    override fun onServiceUpdated(service: NsdServiceInfo) = synchronized(lock) {
                        if (!active || callbacks[identity] !== this) return@synchronized
                        val local = captureResult("Wireless debugging discovery failed.") { NetworkInterface.getNetworkInterfaces().toList()
                            .flatMap { it.inetAddresses.toList() }.toSet() }.getOrElse { failed(it); return@synchronized }
                        if (service.port in 1..65535 && service.hostAddresses.any { it in local }) {
                            endpoints[identity] = Endpoint(identity, service.port)
                        } else endpoints.remove(identity)
                        publish()
                    }
                    override fun onServiceLost() = synchronized(lock) {
                        if (!active || callbacks[identity] !== this) return@synchronized
                        endpoints.remove(identity)
                        publish()
                    }
                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
                callbacks[identity] = callback
                try { manager.registerServiceInfoCallback(info, context.mainExecutor, callback) }
                catch (error: Exception) { failed(error.message ?: "Wireless debugging discovery failed.") }
            }
            override fun onServiceLost(info: NsdServiceInfo) = synchronized(lock) {
                callbacks.remove(info.serviceName)?.let { try { manager.unregisterServiceInfoCallback(it) } catch (_: Exception) { } }
                endpoints.remove(info.serviceName)
                publish()
            }
        }
        try { manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, null as Network?, context.mainExecutor, listener) }
        catch (error: Exception) { failed(error.message ?: "Wireless debugging discovery failed.") }
        publish()
        awaitClose {
            synchronized(lock) {
                active = false
                try { manager.stopServiceDiscovery(listener) } catch (_: Exception) { }
                callbacks.values.forEach { try { manager.unregisterServiceInfoCallback(it) } catch (_: Exception) { } }
                callbacks.clear()
                endpoints.clear()
            }
        }
    }.distinctUntilChanged()
}

suspend fun Flow<Result<List<AdbDiscovery.Endpoint>, String>>.awaitAdbEndpoint(): Result<AdbDiscovery.Endpoint, String> {
    val result = captureResult("Wireless debugging discovery failed.") {
        firstOrNull { it is Result.Failure || it is Result.Success && it.value.isNotEmpty() }
    }.getOrElse { return Result.Failure(it) }
    return result?.map { it.first() } ?: Result.Failure("Wireless debugging discovery stopped before finding this phone.")
}
