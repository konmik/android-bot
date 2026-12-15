package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.util.Result
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

data class BackupReservation(val id: Long)

data class ProjectChangeReservation(val id: Long)

data class ProjectLockState(
    val backupActive: Boolean = false,
    val activeProjectChanges: Int = 0,
    val backupId: Long? = null,
    val changeIds: Set<Long> = emptySet(),
)

class ProjectLock {
    private val sequence = AtomicLong(0L)
    private val mutableState = MutableStateFlow(ProjectLockState())
    val state: StateFlow<ProjectLockState> = mutableState.asStateFlow()

    fun reserveProjectChange(): Result<ProjectChangeReservation, String> {
        val id = sequence.incrementAndGet()
        val previous = mutableState.getAndUpdate { current ->
            if (current.backupId != null) current
            else {
                val next = current.changeIds + id
                current.copy(activeProjectChanges = next.size, changeIds = next)
            }
        }
        return if (previous.backupId != null) Result.Failure("A project backup is being captured.")
        else Result.Success(ProjectChangeReservation(id))
    }

    fun releaseProjectChange(reservation: ProjectChangeReservation) {
        mutableState.update { current ->
            if (reservation.id !in current.changeIds) current
            else {
                val next = current.changeIds - reservation.id
                current.copy(activeProjectChanges = next.size, changeIds = next)
            }
        }
    }

    fun reserveBackup(): Result<BackupReservation, String> {
        val id = sequence.incrementAndGet()
        val previous = mutableState.getAndUpdate { current ->
            if (current.backupId != null || current.changeIds.isNotEmpty()) current
            else current.copy(backupActive = true, backupId = id)
        }
        return if (previous.backupId != null || previous.changeIds.isNotEmpty()) {
            Result.Failure("Projects are unavailable for backup.")
        } else Result.Success(BackupReservation(id))
    }

    fun releaseBackup(reservation: BackupReservation) {
        mutableState.update { current ->
            if (current.backupId == reservation.id) current.copy(backupActive = false, backupId = null) else current
        }
    }
}
