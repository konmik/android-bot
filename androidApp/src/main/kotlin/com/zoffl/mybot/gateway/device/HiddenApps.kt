package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.primitive
import java.util.concurrent.ConcurrentHashMap
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.device.AdbTargetEvents
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies
import com.zoffl.mybot.stateful.device.AdbConnection

enum class ActionDisplay { Physical, Hidden }

class HiddenApps(private val connection: AdbConnection, private val policies: DeviceOwnerPolicies) {
    private sealed interface Target {
        data class Hidden(val connectionGeneration: Long, val generation: Long) : Target
        data class TakenOver(val connectionGeneration: Long, val generation: Long) : Target
        data class Unavailable(val code: String, val message: String) : Target
    }

    private val launchLock = Mutex()
    private val targets = ConcurrentHashMap<String, Target>()
    private val boundOwners = ConcurrentHashMap<String, Long>()
    private val bindLock = Mutex()
    private val clearOwners = ConcurrentHashMap.newKeySet<String>()

    init {
        connection.registerTargetEvents(AdbTargetEvents(
            takenOver = ::takenOver,
            disconnected = { generation ->
                targets.replaceAll { _, target ->
                    if (target is Target.Hidden && target.connectionGeneration == generation) Target.Unavailable("adb_disconnected", "The hidden display disconnected. Launch the app again.") else target
                }
            },
        ))
    }

    suspend fun launch(owner: String, args: JsonObject): Result<JsonObject, DeviceError> = launchLock.withLock {
        val previous = targets[owner]
        val generation = connection.state.value.generation
        var failure: DeviceError? = null
        val pending = Target.Unavailable("hidden_launch_failed", "Hidden app launch did not finish.")
        targets[owner] = pending
        try {
            requireConnected().handleFailure { failure = it; return@withLock Result.Failure(it) }
            for (released in clearOwners.toList()) {
                rpc(released, "clear").handleFailure { failure = it; return@withLock Result.Failure(it) }
                clearOwners.remove(released)
            }
            val result = rpc(owner, "launch", args).getOrElse { failure = it; return@withLock Result.Failure(it) }
            val targetGeneration = validateHiddenLaunchReply(result).getOrElse { failure = it; return@withLock Result.Failure(it) }
            val accepted = targets.compute(owner) { _, current ->
                val connectionState = connection.state.value
                when {
                    generation != connectionState.generation || !connectionState.connected ->
                        Target.Unavailable("adb_disconnected", "The hidden display disconnected. Launch the app again.")
                    current is Target.TakenOver && current.connectionGeneration == generation && current.generation == targetGeneration -> current
                    else -> Target.Hidden(generation, targetGeneration)
                }
            }!!
            when (accepted) {
                is Target.Hidden -> Result.Success(result)
                is Target.TakenOver -> { val error = takeover(); failure = error; Result.Failure(error) }
                is Target.Unavailable -> { val error = DeviceError(accepted.code, accepted.message); failure = error; Result.Failure(error) }
            }
        } finally {
            finishLaunch(owner, pending, previous, generation, failure)
        }
    }

    private fun finishLaunch(owner: String, pending: Target, previous: Target?, generation: Long, failure: DeviceError?) {
        targets.computeIfPresent(owner) { _, current ->
            when {
                current !== pending -> current
                previous is Target.TakenOver && generation == connection.state.value.generation -> previous
                failure != null -> Target.Unavailable(failure.code, failure.message)
                else -> pending
            }
        }
    }

    suspend fun launchVisible(owner: String, args: JsonObject): Result<JsonObject, DeviceError> = launchLock.withLock {
        requireConnected().handleFailure { return@withLock Result.Failure(it) }
        val result = rpc(owner, "visible-launch", args).getOrElse { return@withLock Result.Failure(it) }
        targets.remove(owner)
        clearOwners.remove(owner)
        Result.Success(result)
    }

    fun checkAvailable(owner: String): Result<Unit, DeviceError> = resolveDisplay(owner).map { }

    fun resolveDisplay(owner: String): Result<ActionDisplay, DeviceError> {
        when (val target = targets[owner]) {
            is Target.TakenOver -> return Result.Failure(takeover())
            is Target.Hidden -> {
                val connectionState = connection.state.value
                return if (target.connectionGeneration == connectionState.generation && connectionState.connected) Result.Success(ActionDisplay.Hidden)
                    else Result.Failure(DeviceError("adb_disconnected", "The hidden display disconnected. Launch the app again."))
            }
            is Target.Unavailable -> return Result.Failure(DeviceError(target.code, target.message))
            null -> {
                val policy = policies.policy(owner).getOrElse { return Result.Failure(it) }
                if (policy == DisplayPolicy.VirtualOnly) return Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display before using phone input or screenshots."))
            }
        }
        return Result.Success(ActionDisplay.Physical)
    }
    fun clear(owner: String) {
        targets.remove(owner)
        clearOwners.add(owner)
    }

    suspend fun release(owner: String) = withContext(NonCancellable) {
        launchLock.withLock {
            clear(owner)
            boundOwners.remove(owner)
            val connectionState = connection.state.value
            if (connectionState.connected) {
                when (rpc(owner, "clear")) {
                        is Result.Success -> clearOwners.remove(owner)
                        is Result.Failure -> connection.disconnectTransport(expectedGeneration = connectionState.generation)
                }
            }
        }
    }

    suspend fun command(owner: String, operation: String, args: JsonObject = buildJsonObject {}): Result<JsonObject, DeviceError> {
        val target = targets[owner]
        checkAvailable(owner).handleFailure { return Result.Failure(it) }
        requireConnected().handleFailure { return Result.Failure(it) }
        if (clearOwners.remove(owner)) rpc(owner, "clear").handleFailure { return Result.Failure(it) }
        val guardedArgs = if (target is Target.Hidden) JsonObject(args + ("targetGeneration" to JsonPrimitive(target.generation))) else args
        val result = rpc(owner, operation, guardedArgs).getOrElse { return Result.Failure(it) }
        if (operation != "press" || args.primitive("action")?.contentOrNull != "back") checkAvailable(owner).handleFailure { return Result.Failure(it) }
        return Result.Success(result)
    }

    private fun takeover() = DeviceError("user_takeover", "The user opened this app. Hidden control has stopped.")

    suspend fun unlockScreen(owner: String, kind: CredentialKind, secret: CharArray): Result<Unit, DeviceError> {
        val generation = connection.state.value.generation
        try {
            val result = rpc(owner, "unlock-screen", buildJsonObject {
                put("kind", kind.name)
                put("secret", secret.concatToString())
            }).getOrElse { return Result.Failure(it) }
            return validateScreenUnlockReply(result)
        } catch (cancelled: CancellationException) {
            connection.disconnectTransport(expectedGeneration = generation)
            throw cancelled
        }
    }

    private suspend fun rpc(owner: String, operation: String, args: JsonObject = buildJsonObject {}): Result<JsonObject, DeviceError> {
        if (operation != "bind-owner" && operation != "clear") bindLock.withLock {
            val generation = connection.state.value.generation
            if (boundOwners[owner] != generation) {
                val policy = policies.policy(owner).getOrElse { return Result.Failure(it) }
                rpc(owner, "bind-owner", buildJsonObject { put("policy", policy.name) }).handleFailure { return Result.Failure(it) }
                if (generation != connection.state.value.generation) return Result.Failure(DeviceError("adb_disconnected", "Android debugging disconnected."))
                boundOwners[owner] = generation
            }
        }
        val generation = connection.state.value.generation
        val result = connection.rpc(owner, operation, args)
        if (result is Result.Failure && result.error.code == "user_takeover") {
            targets.computeIfPresent(owner) { _, current ->
                if (current is Target.Hidden && current.connectionGeneration == generation && generation == connection.state.value.generation)
                    Target.TakenOver(generation, current.generation) else current
            }
        }
        return result
    }

    private fun requireConnected() = connection.requireConnected()

    private fun takenOver(owner: String, connectionGeneration: Long, generation: Long) {
        targets.computeIfPresent(owner) { _, current ->
            when {
                connectionGeneration != connection.state.value.generation -> current
                current is Target.Hidden && current.generation != generation -> current
                else -> Target.TakenOver(connectionGeneration, generation)
            }
        }
    }
}
