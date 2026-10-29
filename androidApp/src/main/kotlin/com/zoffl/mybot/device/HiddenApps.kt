package com.zoffl.mybot.device

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.launch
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

object HiddenApps {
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
        AdbConnection.targetEvents = object : AdbTargetEvents {
            override fun takenOver(owner: String) = HiddenApps.takenOver(owner)
            override fun disconnected() {
                targets.replaceAll { _, target ->
                    if (target is Target.Hidden) Target.Unavailable("adb_disconnected", "The hidden display disconnected. Launch the app again.") else target
                }
            }
        }
    }

    suspend fun launch(owner: String, args: JsonObject): JsonObject = launchLock.withLock {
        val previous = targets[owner]
        val generation = AdbConnection.generation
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
                previous == Target.TakenOver && generation == AdbConnection.generation -> Target.TakenOver
                error is DeviceFailure -> Target.Unavailable(error.code, error.message ?: "Hidden app launch failed.")
                else -> Target.Unavailable("hidden_launch_failed", "Hidden app launch did not finish.")
            }
            throw error
        }
    }

    suspend fun launchVisible(owner: String, args: JsonObject): JsonObject = launchLock.withLock {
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

    suspend fun release(owner: String) = withContext(NonCancellable) {
        launchLock.withLock {
            clear(owner)
            boundOwners.remove(owner)
            if (AdbConnection.connected.value) {
                try {
                    rpc(owner, "clear")
                    clearOwners.remove(owner)
                } catch (_: Exception) { AdbConnection.disconnectTransport() }
            }
        }
    }

    suspend fun back(owner: String) {
        if (display(owner) == 0) throw DeviceFailure("hidden_launch_failed", "No hidden app is selected.")
        rpc(owner, "back")
    }

    suspend fun command(owner: String, operation: String, args: JsonObject = buildJsonObject {}): JsonObject {
        check(owner)
        requireConnected()
        if (clearOwners.remove(owner)) rpc(owner, "clear")
        return rpc(owner, operation, args).also {
            if (operation != "press" || args["action"]?.jsonPrimitive?.contentOrNull != "back") check(owner)
        }
    }

    private fun takeover() = DeviceFailure("user_takeover", "The user opened this app. Hidden control has stopped.")

    suspend fun unlockScreen(owner: String, kind: CredentialKind, secret: CharArray) {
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
            val generation = AdbConnection.generation
            if (boundOwners[owner] != generation) {
                val policy = DeviceControl.displayPolicy(owner)
                rpc(owner, "bind-owner", buildJsonObject { put("policy", policy.name) })
                if (generation != AdbConnection.generation) throw DeviceFailure("adb_disconnected", "Android debugging disconnected.")
                boundOwners[owner] = generation
            }
        }
        try {
            return AdbConnection.rpc(owner, operation, args)
        } catch (error: DeviceFailure) {
            if (error.code == "user_takeover") takenOver(owner)
            throw error
        }
    }

    private fun requireConnected() = AdbConnection.requireConnected()

    private fun takenOver(owner: String) {
        targets.computeIfPresent(owner) { _, _ -> Target.TakenOver }
    }
}
