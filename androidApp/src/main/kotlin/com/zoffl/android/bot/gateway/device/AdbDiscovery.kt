package com.zoffl.android.bot.gateway.device

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.map
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AdbEndpoint(val identity: String, val port: Int)

class AdbDiscovery(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    fun endpoints(type: String): Flow<Result<List<AdbEndpoint>, String>> = callbackFlow {
        val manager = context.getSystemService(NsdManager::class.java)
        var active = true
        val endpoints = linkedMapOf<String, AdbEndpoint>()
        val callbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
        fun publish() { trySend(Result.Success(endpoints.values.toList())) }
        fun failed(message: String) {
            if (!active) return
            active = false
            launch { send(Result.Failure(message)); close() }
        }
        fun updateEndpoint(
            identity: String,
            callback: NsdManager.ServiceInfoCallback,
            port: Int,
            hosts: List<InetAddress>,
            local: Set<InetAddress>,
        ) {
            if (!active || callbacks[identity] !== callback) return
            if (isLocalEndpoint(port, hosts, local)) endpoints[identity] = AdbEndpoint(identity, port)
            else endpoints.remove(identity)
            publish()
        }
        fun applyEndpointResult(
            identity: String,
            callback: NsdManager.ServiceInfoCallback,
            port: Int,
            hosts: List<InetAddress>,
            result: Result<Set<InetAddress>, String>,
        ) {
            when (result) {
                is Result.Failure -> failed(result.error)
                is Result.Success -> updateEndpoint(identity, callback, port, hosts, result.value)
            }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) { failed("Wireless debugging discovery failed ($code).") }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!active || callbacks.containsKey(info.serviceName)) return
                val identity = info.serviceName
                val callback = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(code: Int) {
                        if (!active || callbacks[identity] !== this) return
                        callbacks.remove(identity)
                        endpoints.remove(identity)
                        failed("Wireless debugging discovery failed ($code).")
                    }
                    override fun onServiceUpdated(service: NsdServiceInfo) {
                        if (!active || callbacks[identity] !== this) return
                        val port = service.port
                        val hosts = service.hostAddresses.toList()
                        val self = this
                        launch {
                            applyEndpointResult(identity, self, port, hosts, localAddresses())
                        }
                    }
                    override fun onServiceLost() {
                        if (!active || callbacks[identity] !== this) return
                        endpoints.remove(identity)
                        publish()
                    }
                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
                callbacks[identity] = callback
                try { manager.registerServiceInfoCallback(info, context.mainExecutor, callback) }
                catch (error: Exception) { failed(error.message ?: "Wireless debugging discovery failed.") }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                callbacks.remove(info.serviceName)?.let { captureResult({}) { manager.unregisterServiceInfoCallback(it) } }
                endpoints.remove(info.serviceName)
                publish()
            }
        }
        try {
            manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, null as Network?, context.mainExecutor, listener)
            publish()
        } catch (error: Exception) {
            failed(error.message ?: "Wireless debugging discovery failed.")
        }
        awaitClose {
            active = false
            captureResult({}) { manager.stopServiceDiscovery(listener) }
            callbacks.values.forEach { captureResult({}) { manager.unregisterServiceInfoCallback(it) } }
            callbacks.clear()
            endpoints.clear()
        }
    }.buffer(1, BufferOverflow.DROP_OLDEST).distinctUntilChanged().flowOn(dispatchers.mainImmediate)

    suspend fun awaitEndpoint(type: String): Result<AdbEndpoint, String> = endpoints(type).awaitAdbEndpoint()

    private suspend fun localAddresses(): Result<Set<InetAddress>, String> = withContext(dispatchers.io) {
        readLocalAddresses()
    }

    private fun readLocalAddresses(): Result<Set<InetAddress>, String> =
        captureResult("Wireless debugging discovery failed.") {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.toSet()
        }

    private fun isValidPort(port: Int): Boolean = port in 1..65535

    private fun isLocalEndpoint(port: Int, hosts: List<InetAddress>, local: Set<InetAddress>): Boolean =
        isValidPort(port) && hosts.any { it in local }
}

suspend fun Flow<Result<List<AdbEndpoint>, String>>.awaitAdbEndpoint(): Result<AdbEndpoint, String> {
    val result = captureResult("Wireless debugging discovery failed.") {
        firstOrNull { it is Result.Failure || it is Result.Success && it.value.isNotEmpty() }
    }.getOrElse { return Result.Failure(it) }
    return result?.map { it.first() } ?: Result.Failure("Wireless debugging discovery stopped before finding this phone.")
}
