package com.zoffl.mybot.gateway.settings

import android.app.Application

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.writeAtomically

import android.util.AtomicFile
import java.io.File

class ProviderSettings(private val credentials: AtomicFile) {
    constructor(app: Application) : this(AtomicFile(File(app.filesDir, "pi/agent/auth.json")))



    private val backup = File(credentials.baseFile.path + ".bak")
    private val lock = Any()

    fun initialize(): Result<Unit, String> = synchronized(lock) {
        if (credentials.baseFile.exists() || backup.exists()) captureResult("Could not read provider credentials.") { credentials.openRead().use { } }
        else writeAuth()
    }

    private fun writeAuth(): Result<Unit, String> =
        credentials.writeAtomically({ "Could not save provider credentials." }) { stream ->
            stream.write("{}".toByteArray(Charsets.UTF_8))
        }

}
