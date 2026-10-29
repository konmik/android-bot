package com.zoffl.mybot.device

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.NetworkInterface
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import android.net.Network

object AdbDiscovery {
    data class Endpoint(val identity: String, val port: Int)

    fun endpoints(context: Context, type: String): Flow<List<Endpoint>> = callbackFlow {
        val manager = context.getSystemService(NsdManager::class.java)
        val lock = Any()
        var active = true
        val endpoints = linkedMapOf<String, Endpoint>()
        val callbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
        fun publish() { trySend(endpoints.values.toList()) }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) { close(IllegalStateException("Wireless debugging discovery failed ($code).")) }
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
                        val local = NetworkInterface.getNetworkInterfaces().toList()
                            .flatMap { it.inetAddresses.toList() }.toSet()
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
                catch (error: Exception) { close(error) }
            }
            override fun onServiceLost(info: NsdServiceInfo) = synchronized(lock) {
                callbacks.remove(info.serviceName)?.let { runCatching { manager.unregisterServiceInfoCallback(it) } }
                endpoints.remove(info.serviceName)
                publish()
            }
        }
        try { manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, null as Network?, context.mainExecutor, listener) }
        catch (error: Exception) { close(error) }
        awaitClose {
            synchronized(lock) {
                active = false
                runCatching { manager.stopServiceDiscovery(listener) }
                callbacks.values.forEach { runCatching { manager.unregisterServiceInfoCallback(it) } }
                callbacks.clear()
                endpoints.clear()
            }
        }
    }.distinctUntilChanged()
}
