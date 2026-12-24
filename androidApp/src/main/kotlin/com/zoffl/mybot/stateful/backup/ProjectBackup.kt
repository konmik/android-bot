package com.zoffl.mybot.stateful.backup

import android.util.Log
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
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ProjectBackupState {
    data object Idle : ProjectBackupState
    data object Running : ProjectBackupState
    data class Saved(val fileName: String) : ProjectBackupState
    data object Failed : ProjectBackupState
}

private fun initialBackupState(): ProjectBackupState = ProjectBackupState.Idle

private fun clearFailedOnConnectionChange(current: ProjectBackupState): ProjectBackupState =
    if (current is ProjectBackupState.Failed) ProjectBackupState.Idle else current

class ProjectBackup(
    private val settings: BackupSettings,
    private val lock: ProjectLock,
    private val sessions: ProjectSessionRegistry,
    private val archive: BackupArchive,
    private val sftp: BackupSftp,
    dispatchers: AppDispatchers,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("ProjectBackup", "Unexpected project backup observer failure.", error)
    }
    private val scope = CoroutineScope(Job() + dispatchers.mainImmediate + exceptionHandler)
    private val mutableState = MutableStateFlow(initialBackupState())
    val state: StateFlow<ProjectBackupState> = mutableState.asStateFlow()

    init {
        scope.launch {
            settings.state
                .map { (it as? BackupSettingsState.Loaded)?.connection }
                .distinctUntilChanged()
                .drop(1)
                .collect { mutableState.update(::clearFailedOnConnectionChange) }
        }
    }

    suspend fun run(): Result<String, String> {
        val previous = mutableState.getAndUpdate { current ->
            if (current is ProjectBackupState.Running) current else ProjectBackupState.Running
        }
        if (previous is ProjectBackupState.Running) return Result.Failure("A backup is already running.")
        return try {
            val result = settings.load().flatMap { connection -> createAndUploadBackup(connection) }
            currentCoroutineContext().ensureActive()
            mutableState.update {
                when (result) {
                    is Result.Success -> ProjectBackupState.Saved(result.value)
                    is Result.Failure -> ProjectBackupState.Failed
                }
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableState.update { ProjectBackupState.Failed }
            Result.Failure("Could not complete the backup.")
        } finally {
            mutableState.update { if (it is ProjectBackupState.Running) ProjectBackupState.Idle else it }
        }
    }

    private suspend fun createAndUploadBackup(connection: BackupConnection): Result<String, String> {
        if (connection.validationError() != null) return Result.Failure("Invalid backup connection.")
        return runBackupWithCleanup(connection)
    }

    private suspend fun runBackupWithCleanup(connection: BackupConnection): Result<String, String> {
        val artifact = createArchiveUnderLocks().getOrElse { return Result.Failure(it) }
        var cleanup: Result<Unit, String> = Result.Success(Unit)
        val uploaded = try {
            sftp.upload(connection, artifact).map { artifact.name }
        } finally {
            cleanup = withContext(NonCancellable) { archive.remove(artifact) }
        }
        return combineUploadAndCleanup(uploaded, cleanup)
    }

    private suspend fun createArchiveUnderLocks(): Result<BackupArtifact, String> {
        val reservation = lock.reserveBackup().getOrElse { return Result.Failure(it) }
        var created: BackupArtifact? = null
        var returned = false
        return try {
            val result = createArchiveWithSessionsLocked()
            if (result is Result.Success) created = result.value
            returned = true
            result
        } finally {
            try {
                lock.releaseBackup(reservation)
            } finally {
                val orphan = created
                if (!returned && orphan != null) withContext(NonCancellable) { archive.remove(orphan) }
            }
        }
    }

    private suspend fun createArchiveWithSessionsLocked(): Result<BackupArtifact, String> {
        val sessionsReservation = sessions.reserveAllForBackup().getOrElse { return Result.Failure(it) }
        var created: BackupArtifact? = null
        var returned = false
        return try {
            val result = archive.create()
            if (result is Result.Success) created = result.value
            returned = true
            result
        } finally {
            try {
                sessions.releaseAllForBackup(sessionsReservation)
            } finally {
                val orphan = created
                if (!returned && orphan != null) withContext(NonCancellable) { archive.remove(orphan) }
            }
        }
    }

    private fun combineUploadAndCleanup(uploaded: Result<String, String>, cleanup: Result<Unit, String>): Result<String, String> =
        uploaded.flatMap { name -> cleanup.map { name } }
}
