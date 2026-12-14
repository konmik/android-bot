package com.zoffl.mybot.stateful.backup

import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.validationError
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate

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

    private suspend fun createAndUploadBackup(connection: BackupConnection): Result<String, String> {
        connection.validationError()?.let { return Result.Failure(it) }
        val reservation = lock.reserveBackup().getOrElse { return Result.Failure(it) }
        val reserved = mutableListOf<ProjectSession>()
        val file = try {
            for (session in sessions.loadedSessions()) {
                if (!session.reserveBackup()) return Result.Failure("Bot work is running.")
                reserved.add(session)
            }
            archive.create()
        } finally {
            reserved.forEach { it.releaseBackup() }
            lock.releaseBackup(reservation)
        }.getOrElse { return Result.Failure(it) }
        val cleanup: Result<Unit, String>
        val uploaded = try {
            sftp.upload(connection, file)
        } finally {
            cleanup = archive.remove(file)
        }
        return uploaded.flatMap { cleanup.map { file.name } }
    }
}
