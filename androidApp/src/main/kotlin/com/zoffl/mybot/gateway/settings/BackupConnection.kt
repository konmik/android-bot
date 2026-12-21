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

fun BackupConnection.validationError(): String? {
    if (!isValidBackupHost(host)) return "Enter a valid backup host."
    if (!isValidBackupPort(port)) return "Enter a backup port between 1 and 65535."
    if (!isValidBackupUsername(username)) return "Enter a backup username."
    return validatePasswordAndFolder(password, folder)
}

private fun validatePasswordAndFolder(password: String, folder: String): String? {
    if (password.isBlank()) return "Enter a backup password."
    if (!isValidBackupFolder(folder)) return "Enter an absolute backup folder starting with /."
    return null
}

private fun isValidBackupHost(host: String): Boolean {
    if (host.isBlank() || '/' in host) return false
    return hasNoWhitespaceOrControl(host)
}

private fun hasNoWhitespaceOrControl(value: String): Boolean {
    for (ch in value) {
        if (ch.isWhitespace() || ch.isISOControl()) return false
    }
    return true
}

private fun isValidBackupPort(port: String): Boolean {
    val parsed = port.toIntOrNull() ?: return false
    return parsed in 1..65535
}

private fun isValidBackupUsername(username: String): Boolean {
    if (username.isBlank()) return false
    return hasNoControlChars(username)
}

private fun isValidBackupFolder(folder: String): Boolean {
    if (!folder.startsWith('/') || ".." in folder.split('/')) return false
    return hasNoControlChars(folder)
}

private fun hasNoControlChars(value: String): Boolean {
    for (ch in value) {
        if (ch.isISOControl()) return false
    }
    return true
}
