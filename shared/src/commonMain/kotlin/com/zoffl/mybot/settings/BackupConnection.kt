package com.zoffl.mybot.settings

enum class BackupProtocol { FTP, SFTP }

data class BackupConnection(
    val host: String = "",
    val port: String = "21",
    val username: String = "",
    val password: String = "",
    val folder: String = "/",
    val protocol: BackupProtocol = BackupProtocol.FTP,
) {
    fun normalized() = copy(host = host.trim(), port = port.trim(), username = username.trim(), folder = folder.trim())

    fun validationError(): String? = when {
        host.isBlank() || host.any { it.isWhitespace() || it.isISOControl() } || host.contains('/') -> "Enter a valid backup host."
        port.toIntOrNull() !in 1..65535 -> "Enter a backup port between 1 and 65535."
        username.isBlank() || username.any { it.isISOControl() } -> "Enter a backup username."
        password.isBlank() -> "Enter a backup password."
        !folder.startsWith('/') || folder.any { it.isISOControl() } -> "Enter an absolute backup folder starting with /."
        else -> null
    }
}
