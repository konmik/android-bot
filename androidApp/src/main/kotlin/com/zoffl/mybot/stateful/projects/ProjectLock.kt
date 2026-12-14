package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.util.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class BackupReservation

class ProjectChangeReservation

data class ProjectLockState(
    val backupActive: Boolean = false,
    val activeProjectChanges: Int = 0,
)

class ProjectLock {
    private val monitor = Any()
    private var backup: BackupReservation? = null
    private val projectChanges = mutableSetOf<ProjectChangeReservation>()
    private val mutableState = MutableStateFlow(ProjectLockState())
    val state: StateFlow<ProjectLockState> = mutableState.asStateFlow()

    fun reserveProjectChange(): Result<ProjectChangeReservation, String> = synchronized(monitor) {
        if (backup != null) return@synchronized Result.Failure("A project backup is being captured.")
        val reservation = ProjectChangeReservation()
        projectChanges.add(reservation)
        publish()
        Result.Success(reservation)
    }

    fun releaseProjectChange(reservation: ProjectChangeReservation) {
        synchronized(monitor) {
            if (projectChanges.remove(reservation)) publish()
        }
    }

    fun reserveBackup(): Result<BackupReservation, String> = synchronized(monitor) {
        if (backup != null || projectChanges.isNotEmpty()) {
            return@synchronized Result.Failure("Projects are unavailable for backup.")
        }
        val reservation = BackupReservation()
        backup = reservation
        publish()
        Result.Success(reservation)
    }

    fun releaseBackup(reservation: BackupReservation) {
        synchronized(monitor) {
            if (backup === reservation) {
                backup = null
                publish()
            }
        }
    }

    private fun publish() {
        mutableState.value = ProjectLockState(
            backupActive = backup != null,
            activeProjectChanges = projectChanges.size,
        )
    }
}
