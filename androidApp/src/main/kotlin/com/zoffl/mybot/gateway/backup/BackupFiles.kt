package com.zoffl.mybot.gateway.backup

import android.app.Application
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import java.io.File
import java.nio.file.Files

class BackupFiles(private val app: Application) {
    fun create(): Result<File, String> = captureResult("Could not create the backup file.") {
        File.createTempFile("backup-", ".zip", app.cacheDir)
    }

    fun remove(file: File): Result<Unit, String> = captureResult("Could not remove the backup file.") {
        Files.deleteIfExists(file.toPath())
        Unit
    }
}
