package com.zoffl.mybot.backup

import com.zoffl.mybot.projects.ProjectRepository
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.settings.BackupSettings

fun interface BackupTransfer {
    suspend fun run(): String
}

class ProjectBackup internal constructor(
    private val sessions: ProjectSessions,
    private val repository: ProjectRepository,
    private val backups: SessionBackup,
    private val settings: BackupSettings,
) : BackupTransfer {
    override suspend fun run(): String = sessions.whenQuiescent {
        backups.upload(settings.load(), repository.state.value, repository.chatSessionId)
    }
}
