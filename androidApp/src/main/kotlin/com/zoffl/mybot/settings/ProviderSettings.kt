package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.storage.writeAtomically

import android.util.AtomicFile
import java.io.File

class ProviderSettings constructor(private val credentials: AtomicFile) {
    constructor(agentDirectory: File) : this(AtomicFile(File(agentDirectory, "auth.json")))

    private val backup = File(credentials.baseFile.path + ".bak")

    fun initialize(): Result<Unit, String> = synchronized(lock) {
        if (credentials.baseFile.exists() || backup.exists()) captureResult("Could not read provider credentials.") { credentials.openRead().use { } }
        else writeAuth()
    }

    private fun writeAuth(): Result<Unit, String> =
        credentials.writeAtomically({ "Could not save provider credentials." }) { stream ->
            stream.write("{}".toByteArray(Charsets.UTF_8))
        }

    private companion object {
        val lock = Any()
    }
}
