package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.result.Result

interface AgentRuntimeHost {
    fun isAccepting(): Boolean
    fun closeIfUnused()
    fun retain(): Result<AutoCloseable, String>
    fun open(sessionId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy, settings: Boolean = false): Result<AgentConnection, String>
}
