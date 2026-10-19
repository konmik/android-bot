package com.zoffl.mybot.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

class RuntimeStorage(filesDirectory: File) {
    val sessionsDirectory = File(filesDirectory, "sessions")
    val agentDirectory = File(filesDirectory, "agent")

    init {
        synchronized(lock) {
            val root = filesDirectory.canonicalFile
            val migrations = listOf(
                File(filesDirectory, "pi-sessions") to sessionsDirectory,
                File(filesDirectory, "pi-agent") to agentDirectory,
            )
            for ((source, target) in migrations) {
                for (directory in listOf(source, target)) {
                    check(!Files.isSymbolicLink(directory.toPath()) && directory.canonicalFile.parentFile == root) {
                        "Session storage must use app-private folders."
                    }
                    check(!Files.exists(directory.toPath(), LinkOption.NOFOLLOW_LINKS) || directory.isDirectory) {
                        "Session storage must use folders."
                    }
                }
                check(!source.exists() || !target.exists()) {
                    "Conflicting session storage folders must be resolved before continuing."
                }
            }
            for ((source, target) in migrations) {
                if (source.exists()) check(source.renameTo(target)) { "Could not migrate session storage." }
            }
        }
    }

    private companion object {
        val lock = Any()
    }
}
