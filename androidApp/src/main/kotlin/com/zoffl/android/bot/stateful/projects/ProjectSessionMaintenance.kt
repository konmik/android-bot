package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class ProjectSessionMaintenance(
    private val scope: CoroutineScope,
    private val store: ProjectStore,
    private val projectFolder: String?,
    private val lock: Any,
    private val readState: () -> ProjectSessionState,
    private val updateRawDetails: ((ProjectSessionDetails) -> ProjectSessionDetails) -> Unit,
    private val updateProjectedDetails: ((ProjectSessionDetails) -> ProjectSessionDetails) -> Unit,
    private val updateLocalDetails: ((ProjectSessionDetails) -> ProjectSessionDetails) -> Unit,
    private val withGate: suspend (suspend () -> Result<Unit, String>?) -> Result<Unit, String>?,
    private val closeLoadedLocked: suspend () -> Result<Unit, String>,
    private val publishFailure: (String) -> Unit,
) {
    private var idleJob: Job? = null
    private var instructionsJob: Job? = null

    fun scheduleIdleCheck(snapshot: ProjectSessionState) {
        synchronized(lock) {
            if (!canUnloadWhenIdle(snapshot)) {
                cancelIdleCheckLocked()
                return
            }
            startIdleCheckLocked()
        }
    }

    private fun cancelIdleCheckLocked() {
        idleJob?.cancel()
        idleJob = null
        updateRawDetails { it.copy(scheduledIdleRevision = -1L) }
    }

    private fun startIdleCheckLocked() {
        val rev = readState().details.idleRevision
        if (isIdleCheckScheduledFor(rev)) return
        idleJob?.cancel()
        updateRawDetails { it.copy(scheduledIdleRevision = rev) }
        idleJob = scope.launch { runIdleUnload(rev) }
    }

    private fun isIdleCheckScheduledFor(rev: Long): Boolean {
        val job = idleJob
        return job != null && job.isActive && readState().details.scheduledIdleRevision == rev
    }

    private suspend fun runIdleUnload(rev: Long) {
        delay(600_000L)
        val result = withGate { closeIfStillIdleLocked(rev) }
        if (result is Result.Failure) publishFailure(result.error)
    }

    private fun isStillIdleAtRevision(current: ProjectSessionState, rev: Long): Boolean {
        if (current.details.idleRevision != rev) return false
        return canUnloadWhenIdle(current)
    }

    private suspend fun closeIfStillIdleLocked(rev: Long): Result<Unit, String>? =
        if (isStillIdleAtRevision(readState(), rev)) closeLoadedLocked() else null

    fun scheduleInstructionsLoad(data: ProjectSessionDetails, snapshot: ProjectSessionState) {
        val folder = projectFolder ?: return
        if (!snapshot.hasConfirmedEmptyHistory) {
            cancelInstructionsLoad()
            return
        }
        val rev = snapshot.chat.data.historyPageRevision
        if (data.instructionsRevision != rev) startInstructionsLoad(folder, rev)
    }

    private fun cancelInstructionsLoad() {
        synchronized(lock) {
            instructionsJob?.cancel()
            instructionsJob = null
        }
    }

    private fun startInstructionsLoad(folder: String, rev: Long) {
        synchronized(lock) {
            if (readState().details.instructionsRevision == rev) return
            updateProjectedDetails { it.copy(instructionsRevision = rev, botInstructions = null) }
            instructionsJob?.cancel()
            instructionsJob = scope.launch { loadInstructionsForRevision(folder, rev) }
        }
    }

    private suspend fun loadInstructionsForRevision(folder: String, rev: Long) {
        val text = nonBlankInstruction(store.readInstructions(folder))
        currentCoroutineContext().ensureActive()
        updateLocalDetails { current -> applyLoadedInstructions(current, rev, text) }
    }
}
