package com.zoffl.mybot.runtime

import java.io.File

class RuntimeStorage(filesDirectory: File) {
    val sessionsDirectory = File(filesDirectory, "pi/sessions")
    val agentDirectory = File(filesDirectory, "pi/agent")
    val runtimeDirectory = File(filesDirectory, "pi/runtime")
    val binDirectory = File(filesDirectory, "tools/bin")
    val certificate = File(filesDirectory, "tools/node/cert.pem")
    val workspaceDirectory = File(filesDirectory, "workspace")
}
