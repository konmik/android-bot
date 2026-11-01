package com.zoffl.mybot.gateway.backup

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.stateful.projects.ProjectRepository
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.gateway.settings.BackupSettings

fun interface BackupTransfer {
    suspend fun run(): Result<String, String>
}

class ProjectBackup(
    private val sessions: ProjectSessionRegistry,
    private val repository: ProjectRepository,
    private val backups: SessionBackup,
    private val settings: BackupSettings,
) : BackupTransfer {
    override suspend fun run(): Result<String, String> = sessions.whenQuiescent {
        val connection = settings.load().getOrElse { return@whenQuiescent Result.Failure(it) }
        val sessionId = repository.state.value.chatSessionId.getOrElse { return@whenQuiescent Result.Failure(it) }
        backups.upload(connection, repository.state.value, sessionId)
    }
}
