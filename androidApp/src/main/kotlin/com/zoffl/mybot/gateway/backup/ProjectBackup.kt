package com.zoffl.mybot.gateway.backup

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.gateway.settings.BackupSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class ProjectBackup(
    private val projects: ProjectStore,
    private val identities: ChatIdentityStore,
    private val backups: SessionBackup,
    private val settings: BackupSettings,
    private val dispatcher: CoroutineDispatcher,
) {
    suspend fun run(): Result<String, String> = withContext(dispatcher) {
        val connection = settings.load().getOrElse { return@withContext Result.Failure(it) }
        val records = projects.load().getOrElse { return@withContext Result.Failure(it) }
        val sessionId = identities.saved().getOrElse { return@withContext Result.Failure(it) }
        backups.upload(connection, records, sessionId)
    }
}
