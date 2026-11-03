package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.gateway.runtime.AgentConnection
import java.io.BufferedReader

class ProviderEventReader {
    suspend fun read(connection: AgentConnection, onLine: (String) -> Boolean) {
        BufferedReader(connection.input.reader()).use { reader ->
            for (line in reader.lineSequence()) if (!onLine(line)) return
        }
    }
}
