package com.zoffl.mybot.stateful.backup

import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupFiles
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.validationError
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.withContext

sealed interface ProjectBackupState {
    data object Idle : ProjectBackupState
    data object Running : ProjectBackupState
    data class Saved(val fileName: String) : ProjectBackupState
    data class Failed(val connection: BackupConnection?) : ProjectBackupState
}

class ProjectBackup(
    private val settings: BackupSettings,
    private val sessions: ProjectSessionRegistry,
    private val files: BackupFiles,
    private val archive: BackupArchive,
    private val sftp: BackupSftp,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val mutableState = MutableStateFlow<ProjectBackupState>(ProjectBackupState.Idle)
    val state: StateFlow<ProjectBackupState> = mutableState.asStateFlow()

    suspend fun run(): Result<String, String> {
        val previous = mutableState.getAndUpdate { ProjectBackupState.Running }
        if (previous is ProjectBackupState.Running) return Result.Failure("A backup is already running.")
        var attempted = settings.state.value.connection
        return try {
            val result = settings.load().flatMap { connection ->
                attempted = connection
                createAndUploadBackup(connection)
            }
            currentCoroutineContext().ensureActive()
            mutableState.value = when (result) {
                is Result.Success -> ProjectBackupState.Saved(result.value)
                is Result.Failure -> ProjectBackupState.Failed(attempted)
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = ProjectBackupState.Failed(attempted)
            Result.Failure("Could not complete the backup.")
        } finally {
            if (mutableState.value is ProjectBackupState.Running) mutableState.value = ProjectBackupState.Idle
        }
    }

    private suspend fun createAndUploadBackup(connection: BackupConnection): Result<String, String> = withContext(ioDispatcher) {
        connection.validationError()?.let { return@withContext Result.Failure(it) }
        val temporary = files.create().getOrElse { return@withContext Result.Failure(it) }
        val cleanup: Result<Unit, String>
        val uploaded = try {
            val reservation = sessions.reserveBackup().getOrElse { return@withContext Result.Failure(it) }
            val captured = try {
                archive.write(temporary)
            } finally {
                sessions.releaseBackup(reservation)
            }
            captured.flatMap { sftp.upload(connection, temporary) }
        } finally {
            cleanup = files.remove(temporary)
        }
        uploaded.flatMap { cleanup.map { temporary.name } }
    }
}
