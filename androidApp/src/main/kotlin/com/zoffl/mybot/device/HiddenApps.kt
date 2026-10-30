package com.zoffl.mybot.device

import java.util.concurrent.ConcurrentHashMap
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.NonCancellable
import com.zoffl.mybot.settings.CredentialKind

class HiddenApps(private val connection: AdbConnection, private val policies: DeviceOwnerPolicies) {
    private sealed interface Target {
        data class Hidden(val displayId: Int, val taskId: Int) : Target
        data object TakenOver : Target
        data class Unavailable(val code: String, val message: String) : Target
    }

    private val launchLock = Mutex()
    private val targets = ConcurrentHashMap<String, Target>()
    private val boundOwners = ConcurrentHashMap<String, Long>()
    private val bindLock = Mutex()
    private val clearOwners = ConcurrentHashMap.newKeySet<String>()

    init {
        connection.registerTargetEvents(object : AdbTargetEvents {
            override fun takenOver(owner: String) = this@HiddenApps.takenOver(owner)
            override fun disconnected() {
                targets.replaceAll { _, target ->
                    if (target is Target.Hidden) Target.Unavailable("adb_disconnected", "The hidden display disconnected. Launch the app again.") else target
                }
            }
        })
    }

    suspend fun launch(owner: String, args: JsonObject): Result<JsonObject, DeviceError> = launchLock.withLock {
        val previous = targets[owner]
        val generation = connection.state.value.generation
        var failure: DeviceError? = null
        var finished = false
        targets[owner] = Target.Unavailable("hidden_launch_failed", "Hidden app launch did not finish.")
        try {
            requireConnected().handleFailure { failure = it; return@withLock Result.Failure(it) }
            for (released in clearOwners.toList()) {
                rpc(released, "clear").handleFailure { failure = it; return@withLock Result.Failure(it) }
                clearOwners.remove(released)
            }
            val result = rpc(owner, "launch", args).getOrElse { failure = it; return@withLock Result.Failure(it) }
            val displayId = result["displayId"]?.jsonPrimitive?.intOrNull
            val taskId = result["taskId"]?.jsonPrimitive?.intOrNull
            if (displayId == null || taskId == null || displayId <= 0) {
                val message = when {
                    displayId == null -> "Android did not return a hidden display."
                    taskId == null -> "Android did not return an app task."
                    else -> "Android did not create a hidden display."
                }
                val error = DeviceError("hidden_launch_failed", message)
                failure = error
                return@withLock Result.Failure(error)
            }
            targets[owner] = Target.Hidden(displayId, taskId)
            finished = true
            Result.Success(result)
        } finally {
            if (!finished) {
                val error = failure
                targets[owner] = when {
                    previous == Target.TakenOver && generation == connection.state.value.generation -> Target.TakenOver
                    error != null -> Target.Unavailable(error.code, error.message)
                    else -> Target.Unavailable("hidden_launch_failed", "Hidden app launch did not finish.")
                }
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

    suspend fun display(owner: String): Result<Int, DeviceError> {
        val target = targets[owner] ?: run {
            checkAvailable(owner).handleFailure { return Result.Failure(it) }
            return Result.Success(0)
        }
        checkAvailable(owner).handleFailure { return Result.Failure(it) }
        requireConnected().handleFailure { return Result.Failure(it) }
        val result = rpc(owner, "display").getOrElse { return Result.Failure(it) }
        val displayId = result["displayId"]?.jsonPrimitive?.intOrNull
        if (target !is Target.Hidden || displayId != target.displayId) {
            targets[owner] = Target.TakenOver
            return Result.Failure(takeover())
        }
        checkAvailable(owner).handleFailure { return Result.Failure(it) }
        return Result.Success(displayId)
    }

    fun checkAvailable(owner: String): Result<Unit, DeviceError> {
        when (val target = targets[owner]) {
            Target.TakenOver -> return Result.Failure(takeover())
            is Target.Hidden -> return requireConnected()
            is Target.Unavailable -> return Result.Failure(DeviceError(target.code, target.message))
            null -> {
                val policy = policies.policy(owner).getOrElse { return Result.Failure(it) }
                if (policy == DisplayPolicy.VirtualOnly) return Result.Failure(DeviceError("hidden_target_required", "Launch an app on a virtual display before using phone input or screenshots."))
            }
        }
        return Result.Success(Unit)
    }

    fun clear(owner: String) {
        targets.remove(owner)
        clearOwners.add(owner)
    }

    suspend fun release(owner: String) = withContext(NonCancellable) {
        launchLock.withLock {
            clear(owner)
            boundOwners.remove(owner)
            if (connection.state.value.connected) {
                when (rpc(owner, "clear")) {
                        is Result.Success -> clearOwners.remove(owner)
                        is Result.Failure -> connection.disconnectTransport()
                }
            }
        }
    }

    suspend fun back(owner: String): Result<Unit, DeviceError> {
        if (display(owner).getOrElse { return Result.Failure(it) } == 0) return Result.Failure(DeviceError("hidden_launch_failed", "No hidden app is selected."))
        rpc(owner, "back").handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    suspend fun command(owner: String, operation: String, args: JsonObject = buildJsonObject {}): Result<JsonObject, DeviceError> {
        checkAvailable(owner).handleFailure { return Result.Failure(it) }
        requireConnected().handleFailure { return Result.Failure(it) }
        if (clearOwners.remove(owner)) rpc(owner, "clear").handleFailure { return Result.Failure(it) }
        val result = rpc(owner, operation, args).getOrElse { return Result.Failure(it) }
        if (operation != "press" || args["action"]?.jsonPrimitive?.contentOrNull != "back") checkAvailable(owner).handleFailure { return Result.Failure(it) }
        return Result.Success(result)
    }

    private fun takeover() = DeviceError("user_takeover", "The user opened this app. Hidden control has stopped.")

    suspend fun unlockScreen(owner: String, kind: CredentialKind, secret: CharArray): Result<Unit, DeviceError> {
        val result = rpc(owner, "unlock-screen", buildJsonObject {
            put("kind", kind.name)
            put("secret", secret.concatToString())
        }).getOrElse { return Result.Failure(it) }
        if (result["unlocked"]?.jsonPrimitive?.contentOrNull != "true") return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
        return Result.Success(Unit)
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
        val result = connection.rpc(owner, operation, args)
        if (result is Result.Failure && result.error.code == "user_takeover") takenOver(owner)
        return result
    }

    private fun requireConnected() = connection.requireConnected()

    private fun takenOver(owner: String) {
        targets.computeIfPresent(owner) { _, _ -> Target.TakenOver }
    }
}
