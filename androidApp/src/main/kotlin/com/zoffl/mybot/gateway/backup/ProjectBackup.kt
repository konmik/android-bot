package com.zoffl.mybot.gateway.backup

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.gateway.settings.BackupSettings

class ProjectBackup(
    private val sessions: ProjectChats,
    private val repository: StoredProjectRepository,
    private val backups: SessionBackup,
    private val settings: BackupSettings,
) {
    suspend fun run(): Result<String, String> = sessions.whenQuiescent {
        val connection = settings.load().getOrElse { return@whenQuiescent Result.Failure(it) }
        val sessionId = repository.state.value.chatSessionId.getOrElse { return@whenQuiescent Result.Failure(it) }
        backups.upload(connection, repository.state.value, sessionId)
    }
}
