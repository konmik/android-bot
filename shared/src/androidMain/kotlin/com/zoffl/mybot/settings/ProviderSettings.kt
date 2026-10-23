package com.zoffl.mybot.settings

import android.util.AtomicFile
import java.io.File

class ProviderSettings internal constructor(private val credentials: AtomicFile) {
    constructor(agentDirectory: File) : this(AtomicFile(File(agentDirectory, "auth.json")))

    private val backup = File(credentials.baseFile.path + ".bak")

    internal fun initialize() = synchronized(lock) {
        if (credentials.baseFile.exists() || backup.exists()) credentials.openRead().use { }
        else writeAuth()
    }

    private fun writeAuth() {
        val stream = credentials.startWrite()
        try {
            stream.write("{}".toByteArray(Charsets.UTF_8))
            credentials.finishWrite(stream)
        } catch (failure: Exception) {
            credentials.failWrite(stream)
            throw failure
        }
    }

    private companion object {
        val lock = Any()
    }
}
