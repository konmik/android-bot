package com.zoffl.mybot.gateway.settings

data class BackupConnection(
    val host: String = "",
    val port: String = "22",
    val username: String = "",
    val password: String = "",
    val folder: String = "/",
)

fun BackupConnection.normalized(): BackupConnection =
    copy(host = host.trim(), port = port.trim(), username = username.trim(), folder = folder.trim())

fun BackupConnection.validationError(): String? = when {
    host.isBlank() || host.any { it.isWhitespace() || it.isISOControl() } || host.contains('/') -> "Enter a valid backup host."
    port.toIntOrNull() !in 1..65535 -> "Enter a backup port between 1 and 65535."
    username.isBlank() || username.any { it.isISOControl() } -> "Enter a backup username."
    password.isBlank() -> "Enter a backup password."
    !folder.startsWith('/') || folder.any { it.isISOControl() } || ".." in folder.split('/') -> "Enter an absolute backup folder starting with /."
    else -> null
}
