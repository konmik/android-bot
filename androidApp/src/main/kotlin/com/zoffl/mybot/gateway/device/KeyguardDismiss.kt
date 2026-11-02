package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import com.zoffl.mybot.result.captureResult
import java.util.concurrent.TimeUnit

fun dismissKeyguardSurface(): Result<Unit, DeviceError> = captureResult({ error ->
    DeviceError("screen_unlock_failed", error.message ?: "Screen unlock was not confirmed.")
}) {
    val process = ProcessBuilder("wm", "dismiss-keyguard").redirectErrorStream(true).start()
    try { process.waitFor(500, TimeUnit.MILLISECONDS) }
    finally { process.destroy() }
}.map {}
