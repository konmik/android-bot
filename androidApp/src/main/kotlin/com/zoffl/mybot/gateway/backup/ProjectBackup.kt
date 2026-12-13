package com.zoffl.mybot.gateway.backup

import com.zoffl.mybot.gateway.settings.BackupSettingsStore
import com.zoffl.mybot.gateway.settings.validationError
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class ProjectBackup(
    private val store: BackupSettingsStore,
    private val sessions: ProjectSessionRegistry,
    private val files: BackupFiles,
    private val archive: BackupArchive,
    private val sftp: BackupSftp,
    private val dispatcher: CoroutineDispatcher,
) {
    suspend fun run(): Result<String, String> = withContext(dispatcher) {
        val connection = store.read().getOrElse { return@withContext Result.Failure(it) }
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
