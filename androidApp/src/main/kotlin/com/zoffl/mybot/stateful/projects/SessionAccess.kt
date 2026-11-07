package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.chat.ChatControl
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class SessionAvailability { Open, Deleting, Retired }

data class SessionAccessState(
    val availability: SessionAvailability = SessionAvailability.Open,
    val backingUp: Boolean = false,
    val scheduled: Int = 0,
)

class SessionAccess {
    private val gate = Mutex()
    private val turns = Mutex()
    private val jobs = mutableSetOf<Job>()
    private val mutableState = MutableStateFlow(SessionAccessState())
    val state = mutableState.asStateFlow()

    suspend fun <T> open(action: suspend () -> Result<T, String>): Result<T, String> = gate.withLock {
        currentCoroutineContext().ensureActive()
        if (state.value.availability != SessionAvailability.Open) return@withLock Result.Failure("The session is unavailable.")
        action()
    }

    suspend fun send(action: suspend () -> Boolean): Boolean = gate.withLock {
        currentCoroutineContext().ensureActive()
        val current = state.value
        if (current.availability != SessionAvailability.Open || current.backingUp || jobs.isNotEmpty()) return@withLock false
        action()
    }

    suspend fun steer(action: suspend () -> Boolean): Boolean = gate.withLock {
        currentCoroutineContext().ensureActive()
        val current = state.value
        if (current.availability != SessionAvailability.Open || current.backingUp) return@withLock false
        action()
    }

    suspend fun control(action: ChatControl, operation: suspend () -> Boolean): Boolean = gate.withLock {
        currentCoroutineContext().ensureActive()
        val current = state.value
        if (current.availability != SessionAvailability.Open || current.backingUp ||
            action == ChatControl.Clear && jobs.isNotEmpty()) return@withLock false
        operation()
    }

    suspend fun loadHistory(action: suspend () -> Unit) = gate.withLock {
        val current = state.value
        if (current.availability == SessionAvailability.Open && !current.backingUp) action()
    }

    suspend fun update(action: suspend () -> Unit) = gate.withLock {
        if (state.value.availability != SessionAvailability.Retired) action()
    }

    suspend fun <T> inspect(action: suspend () -> T): T = gate.withLock { action() }

    suspend fun acquireScheduled(job: Job): Result<Unit, String> = gate.withLock {
        val current = state.value
        if (current.availability != SessionAvailability.Open || current.backingUp) return@withLock Result.Failure("The session is unavailable.")
        jobs.add(job)
        mutableState.value = current.copy(scheduled = jobs.size)
        Result.Success(Unit)
    }

    suspend fun releaseScheduled(job: Job) = withContext(NonCancellable) {
        gate.withLock {
            jobs.remove(job)
            mutableState.value = state.value.copy(scheduled = jobs.size)
        }
    }

    suspend fun <T> withTurn(action: suspend () -> T): T = turns.withLock { action() }

    suspend fun prepareBackup(isIdle: () -> Boolean): Boolean = gate.withLock {
        val current = state.value
        if (current.availability != SessionAvailability.Open || jobs.isNotEmpty() || !isIdle()) return@withLock false
        mutableState.value = current.copy(backingUp = true)
        true
    }

    suspend fun finishBackup() = gate.withLock {
        mutableState.value = state.value.copy(backingUp = false)
    }

    suspend fun markDeleting() = gate.withLock {
        if (state.value.availability != SessionAvailability.Retired) {
            mutableState.value = state.value.copy(availability = SessionAvailability.Deleting)
        }
    }

    suspend fun <T> unloadForDeletion(action: suspend () -> T): T = gate.withLock {
        jobs.toList().forEach { it.cancel() }
        action()
    }

    suspend fun restore() = gate.withLock {
        if (state.value.availability == SessionAvailability.Deleting) {
            mutableState.value = state.value.copy(availability = SessionAvailability.Open)
        }
    }

    suspend fun retire(action: suspend () -> Unit) = gate.withLock {
        mutableState.value = state.value.copy(availability = SessionAvailability.Retired)
        jobs.toList().forEach { it.cancel() }
        action()
    }
}
