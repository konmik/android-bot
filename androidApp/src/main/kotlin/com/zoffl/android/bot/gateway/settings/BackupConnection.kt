package com.zoffl.android.bot.gateway.settings

import androidx.annotation.StringRes
import com.zoffl.android.bot.R

data class BackupConnection(
    val host: String = "",
    val port: String = "22",
    val username: String = "",
    val password: String = "",
    val folder: String = "/",
)

fun BackupConnection.normalized(): BackupConnection =
    copy(host = host.trim(), port = port.trim(), username = username.trim(), folder = folder.trim())

@StringRes
fun BackupConnection.validationError(): Int? {
    if (!isValidBackupHost(host)) return R.string.backup_error_invalid_host
    if (!isValidBackupPort(port)) return R.string.backup_error_invalid_port
    if (!isValidBackupUsername(username)) return R.string.backup_error_invalid_username
    return validatePasswordAndFolder(password, folder)
}

@StringRes
private fun validatePasswordAndFolder(password: String, folder: String): Int? {
    if (password.isBlank()) return R.string.backup_error_invalid_password
    if (!isValidBackupFolder(folder)) return R.string.backup_error_invalid_folder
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
