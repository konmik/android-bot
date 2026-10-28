package com.zoffl.mybot.runtime

import java.io.File
import java.io.RandomAccessFile


internal class AgentStorage(private val files: File) {
    val root = File(files, "linux/data")
    val sessions = File(root, "sessions")
    val projects = File(root, "projects")
    val workspace = File(root, "workspace")
    val home = File(root, "home")
    val temporary = File(root, "tmp")

    fun <T> prepare(action: () -> T): T = synchronized(storageLock) {
        val linux = File(files, "linux").apply { mkdirs() }
        RandomAccessFile(File(linux, "installation.lock"), "rw").channel.use { channel ->
            channel.lock().use {
                migrate()
                action()
            }
        }
    }

    private fun migrate() {
        val legacy = File(files, "linux/rootfs")
        check(root.isDirectory || root.mkdirs()) { "Could not create agent storage." }
        val marker = File(root, ".migrated")
        if (!marker.exists()) {
            for ((name, target) in listOf("sessions" to sessions, "projects" to projects, "workspace" to workspace)) {
                val source = File(legacy, name)
                if (source.exists()) {
                    check(!target.exists()) { "Both previous and current $name data exist. Agent storage needs repair." }
                    check(source.renameTo(target)) { "Could not migrate $name data." }
                }
            }
            marker.writeText("1")
        }
        for (directory in listOf(sessions, projects, workspace, home, temporary)) {
            check(directory.isDirectory || directory.mkdirs()) { "Could not create agent storage." }
        }
    }

    private companion object {
        val storageLock = Any()
    }
}