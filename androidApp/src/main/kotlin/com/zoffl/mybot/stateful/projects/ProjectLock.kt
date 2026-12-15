package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

data class BackupReservation(val id: Long)

data class ProjectChangeReservation(val id: Long)

data class ProjectLockState(
    val backupActive: Boolean = false,
    val activeProjectChanges: Int = 0,
    val backupId: Long? = null,
    val changeIds: Set<Long> = emptySet(),
)

class ProjectLock(dispatchers: AppDispatchers) {
    private val sequence = AtomicLong(0L)
    private val stateful: Stateful<ProjectLockState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = ProjectLockState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProjectLockState> = stateful.state

    fun reserveProjectChange(): Result<ProjectChangeReservation, String> {
        val id = sequence.incrementAndGet()
        var blocked = false
        stateful.update {
            if (backupId != null) {
                blocked = true
                this
            } else {
                blocked = false
                val next = changeIds + id
                copy(activeProjectChanges = next.size, changeIds = next)
            }
        }
        return if (blocked) Result.Failure("A project backup is being captured.")
        else Result.Success(ProjectChangeReservation(id))
    }

    fun releaseProjectChange(reservation: ProjectChangeReservation) {
        stateful.update {
            if (reservation.id !in changeIds) this
            else {
                val next = changeIds - reservation.id
                copy(activeProjectChanges = next.size, changeIds = next)
            }
        }
    }

    fun reserveBackup(): Result<BackupReservation, String> {
        val id = sequence.incrementAndGet()
        var blocked = false
        stateful.update {
            if (backupId != null || changeIds.isNotEmpty()) {
                blocked = true
                this
            } else {
                blocked = false
                copy(backupActive = true, backupId = id)
            }
        }
        return if (blocked) Result.Failure("Projects are unavailable for backup.")
        else Result.Success(BackupReservation(id))
    }

    fun releaseBackup(reservation: BackupReservation) {
        stateful.update {
            if (backupId == reservation.id) copy(backupActive = false, backupId = null) else this
        }
    }
}
