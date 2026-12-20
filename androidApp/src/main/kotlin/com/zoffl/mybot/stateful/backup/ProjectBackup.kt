package com.zoffl.mybot.stateful.backup

import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupArtifact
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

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
    private val runGate = Mutex()
    private val stateful: Stateful<ProjectBackupState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = ProjectBackupState.Idle,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProjectBackupState> = stateful.state

    suspend fun run(): Result<String, String> {
        if (!runGate.tryLock()) return Result.Failure("A backup is already running.")
        stateful.update { ProjectBackupState.Running }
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
            runGate.unlock()
        }
    }

    private suspend fun createAndUploadBackup(connection: BackupConnection): Result<String, String> {
        connection.validationError()?.let { return Result.Failure(it) }
        var created: BackupArtifact? = null
        var cleanup: Result<Unit, String> = Result.Success(Unit)
        val uploaded = try {
            val reservation = lock.reserveBackup().getOrElse { return Result.Failure(it) }
            val artifact = try {
                val sessionsReservation = sessions.reserveAllForBackup().getOrElse { return Result.Failure(it) }
                try {
                    archive.create().also { if (it is Result.Success) created = it.value }
                } finally {
                    sessions.releaseAllForBackup(sessionsReservation)
                }
            } finally {
                lock.releaseBackup(reservation)
            }.getOrElse { return Result.Failure(it) }
            sftp.upload(connection, artifact).map { artifact.name }
        } finally {
            created?.let { artifact ->
                cleanup = withContext(NonCancellable) { archive.remove(artifact) }
            }
        }
        return uploaded.flatMap { name -> cleanup.map { name } }
    }
}
