package com.zoffl.mybot.stateful.backup

import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.validationError
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

sealed interface ProjectBackupState {
    data object Idle : ProjectBackupState
    data object Running : ProjectBackupState
    data class Saved(val fileName: String) : ProjectBackupState
    data class Failed(val connection: BackupConnection?) : ProjectBackupState
}

class ProjectBackup(
    private val settings: BackupSettings,
    private val lock: ProjectLock,
    private val sessions: ProjectSessionRegistry,
    private val archive: BackupArchive,
    private val sftp: BackupSftp,
    dispatchers: AppDispatchers,
) {
    private val stateful: Stateful<ProjectBackupState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = ProjectBackupState.Idle,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProjectBackupState> = stateful.state

    suspend fun run(): Result<String, String> {
        var alreadyRunning = false
        stateful.update {
            alreadyRunning = this is ProjectBackupState.Running
            ProjectBackupState.Running
        }
        if (alreadyRunning) return Result.Failure("A backup is already running.")
        var attempted: BackupConnection? = null
        return try {
            val result = settings.load().flatMap { connection ->
                attempted = connection
                createAndUploadBackup(connection)
            }
            currentCoroutineContext().ensureActive()
            stateful.update {
                when (result) {
                    is Result.Success -> ProjectBackupState.Saved(result.value)
                    is Result.Failure -> ProjectBackupState.Failed(attempted)
                }
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            stateful.update { ProjectBackupState.Failed(attempted) }
            Result.Failure("Could not complete the backup.")
        } finally {
            stateful.update { if (this is ProjectBackupState.Running) ProjectBackupState.Idle else this }
        }
    }

    private suspend fun createAndUploadBackup(connection: BackupConnection): Result<String, String> {
        connection.validationError()?.let { return Result.Failure(it) }
        val reservation = lock.reserveBackup().getOrElse { return Result.Failure(it) }
        val artifact = try {
            val sessionsReservation = sessions.reserveAllForBackup().getOrElse { return Result.Failure(it) }
            try {
                archive.create()
            } finally {
                sessions.releaseAllForBackup(sessionsReservation)
            }
        } finally {
            lock.releaseBackup(reservation)
        }.getOrElse { return Result.Failure(it) }
        val cleanup: Result<Unit, String>
        val uploaded = try {
            sftp.upload(connection, artifact)
        } finally {
            cleanup = archive.remove(artifact)
        }
        return uploaded.flatMap { cleanup.map { artifact.name } }
    }
}
