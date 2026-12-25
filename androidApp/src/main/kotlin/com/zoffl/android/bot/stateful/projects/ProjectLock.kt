package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import java.util.UUID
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
    private val stateful: Stateful<ProjectLockState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = ProjectLockState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProjectLockState> = stateful.state

    fun reserveProjectChange(): Result<ProjectChangeReservation, String> {
        val id = UUID.randomUUID().mostSignificantBits
        stateful.update {
            if (backupId != null) this
            else {
                val next = changeIds + id
                copy(activeProjectChanges = next.size, changeIds = next)
            }
        }
        return if (id in state.value.changeIds) Result.Success(ProjectChangeReservation(id))
        else Result.Failure("A project backup is being captured.")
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
        val id = UUID.randomUUID().mostSignificantBits
        stateful.update {
            if (backupId != null || changeIds.isNotEmpty()) this
            else copy(backupActive = true, backupId = id)
        }
        return if (state.value.backupId == id) Result.Success(BackupReservation(id))
        else Result.Failure("Projects are unavailable for backup.")
    }

    fun releaseBackup(reservation: BackupReservation) {
        stateful.update {
            if (backupId == reservation.id) copy(backupActive = false, backupId = null) else this
        }
    }
}
