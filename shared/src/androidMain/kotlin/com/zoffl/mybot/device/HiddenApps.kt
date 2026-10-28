package com.zoffl.mybot.device

import android.content.Context
import android.app.Application
import androidx.core.content.edit
import androidx.core.net.toUri
import android.os.Build
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import android.util.AtomicFile
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.PairingConnectionCtx
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLContextSpi
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object HiddenApps {
    private sealed interface Target {
        data class Hidden(val displayId: Int, val taskId: Int) : Target
        data object TakenOver : Target
        data class Unavailable(val code: String, val message: String) : Target
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val setupLock = Mutex()
    private val writeLock = Mutex()
    private val launchLock = Mutex()
    private val transportLock = Any()
    private val targets = ConcurrentHashMap<String, Target>()
    private val boundOwners = ConcurrentHashMap<String, Long>()
    private val bindLock = Mutex()
    private val clearOwners = ConcurrentHashMap.newKeySet<String>()
    private val transportGeneration = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val mutableConnected = MutableStateFlow(false)
    val connected = mutableConnected.asStateFlow()
    @Volatile private var context: Application? = null
    @Volatile private var manager: Manager? = null
    @Volatile private var stream: AdbStream? = null

    private val discoveryLock = Any()
    private val mutableEnabled = MutableStateFlow(false)
    val enabled = mutableEnabled.asStateFlow()
    private val mutableSetupGeneration = MutableStateFlow(0L)
    val setupGeneration = mutableSetupGeneration.asStateFlow()
    @Volatile private var discovery: Job? = null
    @Volatile private var activeSetup: Job? = null

    @Synchronized
    fun start(context: Context) {
        val application = context.applicationContext
        require(application is Application) { "Device control requires an application context." }
        val started = this.context != null
        this.context = application
        if (started) return
        mutableEnabled.value = context.getSharedPreferences("adb", Context.MODE_PRIVATE).getBoolean("enabled", false)
        discoverConnection()
    }

    fun enableAutoConnect(generation: Long = mutableSetupGeneration.value) {
        synchronized(discoveryLock) {
            if (generation != mutableSetupGeneration.value) return
            mutableEnabled.value = true
            requireContext().getSharedPreferences("adb", Context.MODE_PRIVATE).edit { putBoolean("enabled", true) }
            if (mutableConnected.value) {
                discovery?.cancel()
                discovery = null
            } else discoverConnection()
        }
    }

    private class Connected : RuntimeException()

    private fun discoverConnection() = synchronized(discoveryLock) {
        if (!mutableEnabled.value || mutableConnected.value || discovery?.isActive == true) return@synchronized
        val generation = mutableSetupGeneration.value
        discovery = scope.launch {
            try {
                AdbDiscovery.endpoints(requireContext(), "_adb-tls-connect._tcp.").collectLatest { endpoints ->
                    if (mutableConnected.value) throw Connected()
                    var delayMillis = 1_000L
                    while (endpoints.isNotEmpty() && !mutableConnected.value && mutableEnabled.value && generation == mutableSetupGeneration.value) {
                        for ((_, port) in endpoints) {
                            try {
                                setupLock.withLock {
                                    if (mutableConnected.value || !mutableEnabled.value || generation != mutableSetupGeneration.value) return@withLock
                                    connectLocked(port, generation)
                                }
                                if (mutableConnected.value) throw Connected()
                            } catch (error: Connected) { throw error }
                            catch (_: TimeoutCancellationException) { }
                            catch (error: CancellationException) { throw error }
                            catch (_: Exception) { }
                        }
                        delay(delayMillis.milliseconds)
                        delayMillis = (delayMillis * 2).coerceAtMost(30_000L)
                    }
                }
            } catch (_: Connected) { }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { }
        }
    }

    suspend fun pair(pairingPort: Int, code: String) = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            require(pairingPort in 1..65535) { "Enter a valid pairing port." }
            require(code.matches(Regex("[0-9]{6}"))) { "Enter the six-digit pairing code." }
            withContext(Dispatchers.IO) {
                val client = manager ?: Manager(requireContext()).also { manager = it }
                val pairing = PairingConnectionCtx("127.0.0.1", pairingPort, code.toByteArray(),
                    client.identity.first, client.identity.second, "MyBot")
                val field = PairingConnectionCtx::class.java.getDeclaredField("mSslContext").apply { isAccessible = true }
                val sockets = PairingSockets(field.get(pairing) as SSLContext)
                field.set(pairing, sockets.context)
                val job = scope.async {
                    try { pairing.start() } finally { runCatching { pairing.close() }; sockets.close() }
                }
                try {
                    withTimeout(20.seconds) { job.await() }
                } finally {
                    sockets.close()
                    job.cancel()
                }
            }
        } finally { activeSetup = null }
    }

    suspend fun connect(port: Int) = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            val generation = mutableSetupGeneration.value
            connectLocked(port, generation)
            enableAutoConnect(generation)
        } finally { activeSetup = null }
    }

    private suspend fun connectLocked(port: Int, generation: Long) {
        require(port in 1..65535) { "Enter a valid connection port." }
        disconnectTransport(false)
        withContext(Dispatchers.IO) {
            val client = Manager(requireContext())
            synchronized(transportLock) { manager = client }
            try {
                withTimeout(30.seconds) {
                    if (!runInterruptible { client.connect("127.0.0.1", port) }) {
                        throw DeviceFailure("adb_disconnected", "Android debugging connection failed.")
                    }
                    val path = requireContext().applicationInfo.sourceDir
                    val quoted = "'" + path.replace("'", "'\\''") + "'"
                    val packageName = requireContext().packageName
                    val channel = runInterruptible { client.openStream("shell:CLASSPATH=$quoted exec app_process /system/bin com.zoffl.mybot.device.HiddenAppServer $packageName") }
                    synchronized(transportLock) { stream = channel }
                    val ready = CompletableDeferred<Unit>()
                    scope.launch { read(channel, ready) }
                    withTimeout(15.seconds) { ready.await() }
                    synchronized(transportLock) {
                        if (generation != mutableSetupGeneration.value || stream !== channel) throw DeviceFailure("adb_disconnected", "The Android debugging helper stopped.")
                        mutableConnected.value = true
                    }
                }
            } catch (error: Throwable) {
                disconnectTransport(false)
                throw error
            }
        }
    }

    suspend fun disconnect() {
        synchronized(discoveryLock) {
            mutableEnabled.value = false
            mutableSetupGeneration.value += 1
            requireContext().getSharedPreferences("adb", Context.MODE_PRIVATE).edit { putBoolean("enabled", false) }
            discovery?.cancel()
            discovery = null
            activeSetup?.cancel()
            disconnectTransport(false)
        }
        setupLock.withLock { disconnectTransport(false) }
    }

    suspend fun launch(owner: String, args: JsonObject): JsonObject = launchLock.withLock {
        val previous = targets[owner]
        val generation = transportGeneration.get()
        targets[owner] = Target.Unavailable("hidden_launch_failed", "Hidden app launch did not finish.")
        try {
            requireConnected()
            for (released in clearOwners.toList()) {
                rpc(released, "clear")
                clearOwners.remove(released)
            }
            val result = rpc(owner, "launch", args)
            val displayId = result["displayId"]?.jsonPrimitive?.intOrNull
                ?: throw DeviceFailure("hidden_launch_failed", "Android did not return a hidden display.")
            val taskId = result["taskId"]?.jsonPrimitive?.intOrNull
                ?: throw DeviceFailure("hidden_launch_failed", "Android did not return an app task.")
            if (displayId <= 0) throw DeviceFailure("hidden_launch_failed", "Android did not create a hidden display.")
            targets[owner] = Target.Hidden(displayId, taskId)
            result
        } catch (error: Throwable) {
            targets[owner] = when {
                previous == Target.TakenOver && generation == transportGeneration.get() -> Target.TakenOver
                error is DeviceFailure -> Target.Unavailable(error.code, error.message ?: "Hidden app launch failed.")
                else -> Target.Unavailable("hidden_launch_failed", "Hidden app launch did not finish.")
            }
            throw error
        }
    }

    internal suspend fun launchVisible(owner: String, args: JsonObject): JsonObject = launchLock.withLock {
        requireConnected()
        val result = rpc(owner, "visible-launch", args)
        targets.remove(owner)
        clearOwners.remove(owner)
        result
    }

    suspend fun display(owner: String): Int {
        val target = targets[owner] ?: run { check(owner); return 0 }
        check(owner)
        requireConnected()
        val result = rpc(owner, "display")
        val displayId = result["displayId"]?.jsonPrimitive?.intOrNull
        if (target !is Target.Hidden || displayId != target.displayId) {
            targets[owner] = Target.TakenOver
            throw takeover()
        }
        check(owner)
        return displayId
    }

    fun check(owner: String) {
        when (val target = targets[owner]) {
            Target.TakenOver -> throw takeover()
            is Target.Hidden -> requireConnected()
            is Target.Unavailable -> throw DeviceFailure(target.code, target.message)
            null -> if (DeviceControl.displayPolicy(owner) == DisplayPolicy.VirtualOnly) throw DeviceFailure("hidden_target_required", "Launch an app on a virtual display before using phone input or screenshots.")
        }
    }

    fun clear(owner: String) {
        targets.remove(owner)
        clearOwners.add(owner)
    }

    suspend fun release(owner: String) = withContext(kotlinx.coroutines.NonCancellable) {
        launchLock.withLock {
            clear(owner)
            boundOwners.remove(owner)
            if (connected.value) {
                try {
                    rpc(owner, "clear")
                    clearOwners.remove(owner)
                } catch (_: Exception) { disconnectTransport() }
            }
        }
    }

    suspend fun back(owner: String) {
        if (display(owner) == 0) throw DeviceFailure("hidden_launch_failed", "No hidden app is selected.")
        rpc(owner, "back")
    }

    internal suspend fun command(owner: String, operation: String, args: JsonObject = buildJsonObject {}): JsonObject {
        check(owner)
        requireConnected()
        if (clearOwners.remove(owner)) rpc(owner, "clear")
        return rpc(owner, operation, args).also {
            if (operation != "press" || args["action"]?.jsonPrimitive?.contentOrNull != "back") check(owner)
        }
    }

    private fun requireContext() = context ?: error("Device control has not started.")

    private fun requireConnected() {
        if (!mutableConnected.value) throw DeviceFailure("adb_disconnected", "Connect ADB in Settings to control the phone.")
    }

    private fun takeover() = DeviceFailure("user_takeover", "The user opened this app. Hidden control has stopped.")

    internal suspend fun unlockScreen(owner: String, kind: com.zoffl.mybot.settings.CredentialKind, secret: CharArray) {
        val result = rpc(owner, "unlock-screen", buildJsonObject {
            put("kind", kind.name)
            put("secret", secret.concatToString())
        })
        if (result["unlocked"]?.jsonPrimitive?.contentOrNull != "true") {
            throw DeviceFailure("screen_unlock_failed", "Screen unlock was not confirmed.")
        }
    }

    private suspend fun rpc(owner: String, operation: String, args: JsonObject = buildJsonObject {}): JsonObject {
        if (operation != "bind-owner" && operation != "clear") bindLock.withLock {
            val generation = transportGeneration.get()
            if (boundOwners[owner] != generation) {
                val policy = DeviceControl.displayPolicy(owner)
                rpc(owner, "bind-owner", buildJsonObject { put("policy", policy.name) })
                if (generation != transportGeneration.get()) throw DeviceFailure("adb_disconnected", "Android debugging disconnected.")
                boundOwners[owner] = generation
            }
        }
        requireConnected()
        val id = UUID.randomUUID().toString()
        val result = CompletableDeferred<JsonObject>()
        pending[id] = result
        try {
            withTimeout(12.seconds) {
                writeLock.withLock {
                    val channel = stream ?: throw DeviceFailure("adb_disconnected", "Android debugging disconnected.")
                    val data = buildJsonObject {
                        put("id", id)
                        put("owner", owner)
                        put("operation", operation)
                        put("args", args)
                    }.toString().toByteArray()
                    if (data.size > 1_000_000) throw DeviceFailure("invalid_arguments", "The hidden intent is too large.")
                    try {
                        withContext(Dispatchers.IO) {
                            channel.openOutputStream().apply { write(data); write(10); flush() }
                        }
                    } finally { if (operation == "unlock-screen") data.fill(0) }
                }
                return@withTimeout result.await()
            }.let { return it }
        } catch (error: DeviceFailure) {
            if (error.code == "user_takeover") targets[owner] = Target.TakenOver
            throw error
        } catch (error: CancellationException) {
            if (operation == "unlock-screen") {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(500.milliseconds) {
                        writeLock.withLock {
                            runCatching {
                                stream?.openOutputStream()?.apply {
                                    write((buildJsonObject { put("id", UUID.randomUUID().toString()); put("operation", "cancel-unlock"); put("attempt", id) }.toString() + "\n").toByteArray())
                                    flush()
                                }
                            }
                        }
                    }
                }
            }
            if (operation !in setOf("capture", "display", "ping", "bind-owner")) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { disconnectTransport() }
            }
            throw error
        } finally {
            pending.remove(id)
        }
    }

    private fun read(channel: AdbStream, ready: CompletableDeferred<Unit>) {
        try {
            val input = BufferedReader(InputStreamReader(channel.openInputStream()))
            while (true) {
                val line = readLine(input) ?: break
                if (!line.startsWith("{")) continue
                val value = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                when (value["event"]?.jsonPrimitive?.contentOrNull) {
                    "ready" -> ready.complete(Unit)
                    "takeover" -> value["owner"]?.jsonPrimitive?.contentOrNull?.let { owner ->
                        targets.computeIfPresent(owner) { _, _ -> Target.TakenOver }
                    }
                }
                val id = value["id"]?.jsonPrimitive?.contentOrNull ?: continue
                val promise = pending[id] ?: continue
                val failure = value["error"]?.jsonObject
                if (failure == null) promise.complete(value["result"]?.jsonObject ?: buildJsonObject {})
                else {
                    val code = failure["code"]?.jsonPrimitive?.contentOrNull ?: "hidden_launch_failed"
                    val owner = value["owner"]?.jsonPrimitive?.contentOrNull
                    if (code == "user_takeover" && owner != null) targets[owner] = Target.TakenOver
                    promise.completeExceptionally(DeviceFailure(code,
                        failure["message"]?.jsonPrimitive?.contentOrNull ?: "Hidden app control failed."))
                }
            }
        } catch (error: Exception) {
            ready.completeExceptionally(error)
        } finally {
            ready.completeExceptionally(DeviceFailure("adb_disconnected", "The Android debugging helper stopped."))
            synchronized(transportLock) { if (stream === channel) disconnectTransport() }
        }
    }

    private fun readLine(input: BufferedReader): String? {
        val result = StringBuilder()
        while (true) {
            val value = input.read()
            if (value == -1) return result.toString().takeIf { it.isNotEmpty() }
            if (value == 10) return result.toString()
            if (result.length >= 16_777_216) throw DeviceFailure("failed", "The hidden helper response is too large.")
            if (value != 13) result.append(value.toChar())
        }
    }

    private fun disconnectTransport(reconnect: Boolean = true) = synchronized(transportLock) {
        val wasConnected = mutableConnected.value
        mutableConnected.value = false
        transportGeneration.incrementAndGet()
        targets.replaceAll { _, target ->
            if (target is Target.Hidden) Target.Unavailable("adb_disconnected", "The hidden display disconnected. Launch the app again.") else target
        }
        AdbInputLeases.clear()
        context?.let { app ->
            scope.launch {
                runCatching { app.contentResolver.call("content://${app.packageName}.adb-input".toUri(), "recover", null, android.os.Bundle()) }
            }
        }
        val channel = stream
        stream = null
        runCatching { channel?.close() }
        val client = manager
        manager = null
        runCatching { client?.disconnect() }
        pending.values.forEach { it.completeExceptionally(DeviceFailure("adb_disconnected", "Android debugging disconnected.")) }
        pending.clear()
        if (reconnect && wasConnected) scope.launch {
            discovery?.join()
            discoverConnection()
        }
    }

    private class Manager(context: Context) : AbsAdbConnectionManager() {
        val identity: Pair<PrivateKey, Certificate>

        init {
            api = Build.VERSION.SDK_INT
            setTimeout(10, TimeUnit.SECONDS)
            isThrowOnUnauthorised = false
            val file = AtomicFile(File(context.noBackupFilesDir, "adb-identity.p12"))
            val store = KeyStore.getInstance("PKCS12")
            if (file.baseFile.exists()) file.openRead().use { store.load(it, CharArray(0)) }
            else {
                store.load(null, CharArray(0))
                val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val name = X500Name("CN=MyBot")
                val info = X509CertInfo().apply {
                    set("version", CertificateVersion(2))
                    set("serialNumber", CertificateSerialNumber(SecureRandom().nextInt().and(Int.MAX_VALUE)))
                    set("algorithmID", CertificateAlgorithmId(AlgorithmId.get("SHA256withRSA")))
                    set("subject", CertificateSubjectName(name))
                    set("issuer", CertificateIssuerName(name))
                    set("key", CertificateX509Key(key.public))
                    set("validity", CertificateValidity(Date(System.currentTimeMillis() - 86_400_000),
                        Date(System.currentTimeMillis() + 315_360_000_000)))
                }
                val certificate = X509CertImpl(info).apply { sign(key.private, "SHA256withRSA") }
                store.setKeyEntry("adb", key.private, CharArray(0), arrayOf(certificate))
                val output = file.startWrite()
                try { store.store(output, CharArray(0)); file.finishWrite(output) }
                catch (error: Throwable) { file.failWrite(output); throw error }
            }
            identity = (store.getKey("adb", CharArray(0)) as PrivateKey) to store.getCertificate("adb")
        }

        override fun getPrivateKey(): PrivateKey = identity.first
        override fun getCertificate(): Certificate = identity.second
        override fun getDeviceName(): String = "MyBot"
    }

    private class PairingSockets(delegate: SSLContext) : SSLSocketFactory() {
        private val factory = delegate.socketFactory
        private val active = AtomicReference<Socket?>()
        val context = object : SSLContext(object : SSLContextSpi() {
            override fun engineInit(keys: Array<out KeyManager>?, trusts: Array<out TrustManager>?, random: SecureRandom?) = Unit
            override fun engineGetSocketFactory(): SSLSocketFactory = this@PairingSockets
            override fun engineGetServerSocketFactory(): SSLServerSocketFactory = delegate.serverSocketFactory
            override fun engineCreateSSLEngine(): SSLEngine = delegate.createSSLEngine()
            override fun engineCreateSSLEngine(host: String?, port: Int): SSLEngine = delegate.createSSLEngine(host, port)
            override fun engineGetServerSessionContext(): SSLSessionContext = delegate.serverSessionContext
            override fun engineGetClientSessionContext(): SSLSessionContext = delegate.clientSessionContext
        }, delegate.provider, delegate.protocol) {}

        fun close() { runCatching { active.getAndSet(null)?.close() } }
        override fun getDefaultCipherSuites(): Array<String> = factory.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = factory.supportedCipherSuites
        override fun createSocket(socket: Socket, host: String, port: Int, close: Boolean): Socket {
            active.set(socket)
            socket.soTimeout = 15_000
            return factory.createSocket(socket, host, port, close).also { active.set(it); it.soTimeout = 15_000 }
        }
        override fun createSocket(host: String, port: Int): Socket = factory.createSocket(host, port)
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = factory.createSocket(host, port, local, localPort)
        override fun createSocket(host: InetAddress, port: Int): Socket = factory.createSocket(host, port)
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = factory.createSocket(host, port, local, localPort)
    }
}
