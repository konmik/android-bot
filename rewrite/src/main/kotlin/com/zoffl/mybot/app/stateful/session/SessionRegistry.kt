package com.zoffl.mybot.app.stateful.session

import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiHost
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.map
import java.util.concurrent.ConcurrentHashMap

class SessionRegistry(
    private val storage: ProjectStorage,
    private val pi: PiGateway,
    private val host: PiHost,
    private val dispatchers: AppDispatchers,
) {
    private val entries = ConcurrentHashMap<String, PiSession>()

    suspend fun resolve(cwd: String): Result<PiSession, String> =
        storage.resolveChatDirectory(cwd).map { directory ->
            entries.computeIfAbsent(directory) { PiSession(pi, host, dispatchers, directory) }
        }
}
