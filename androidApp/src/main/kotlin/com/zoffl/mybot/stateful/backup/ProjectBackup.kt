package com.zoffl.mybot.stateful.backup

import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupArtifact
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.validationError
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

sealed interface ProjectBackupState {
    data object Idle : ProjectBackupState
    data object Running : ProjectBackupState
    data class Saved(val fileName: String) : ProjectBackupState
    data class Failed(val connection: BackupConnection?) : ProjectBackupState
}

private fun reduceBackupState(
    current: ProjectBackupState,
    settingsState: BackupSettingsState,
): ProjectBackupState =
    if (current is ProjectBackupState.Failed && settingsState is BackupSettingsState.Loaded && settingsState.connection != current.connection) {
        ProjectBackupState.Idle
    } else {
        current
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
        reduce = { settingsState -> reduceBackupState(this, settingsState) },
        combined = settings.state,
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
        if (connection.validationError() != null) return Result.Failure("Invalid backup connection.")
        return runBackupWithCleanup(connection)
    }

    private suspend fun runBackupWithCleanup(connection: BackupConnection): Result<String, String> {
        var created: BackupArtifact? = null
        var cleanup: Result<Unit, String> = Result.Success(Unit)
        val uploaded = try {
            val artifact = createArchiveUnderLocks { created = it }.getOrElse { return Result.Failure(it) }
            sftp.upload(connection, artifact).map { artifact.name }
        } finally {
            val artifactToRemove = created
            if (artifactToRemove != null) {
                cleanup = withContext(NonCancellable) { archive.remove(artifactToRemove) }
            }
        }
        return combineUploadAndCleanup(uploaded, cleanup)
    }

    private suspend fun createArchiveUnderLocks(onCreated: (BackupArtifact) -> Unit): Result<BackupArtifact, String> {
        val reservation = lock.reserveBackup().getOrElse { return Result.Failure(it) }
        return try {
            createArchiveWithSessionsLocked(onCreated)
        } finally {
            lock.releaseBackup(reservation)
        }
    }

    private suspend fun createArchiveWithSessionsLocked(onCreated: (BackupArtifact) -> Unit): Result<BackupArtifact, String> {
        val sessionsReservation = sessions.reserveAllForBackup().getOrElse { return Result.Failure(it) }
        return try {
            val result = archive.create()
            if (result is Result.Success) onCreated(result.value)
            result
        } finally {
            sessions.releaseAllForBackup(sessionsReservation)
        }
    }

    private fun combineUploadAndCleanup(uploaded: Result<String, String>, cleanup: Result<Unit, String>): Result<String, String> =
        uploaded.flatMap { name -> cleanup.map { name } }
}
