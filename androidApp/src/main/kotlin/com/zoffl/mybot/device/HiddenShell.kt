package com.zoffl.mybot.device

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

internal object HiddenShell {
    fun command(vararg args: String): String {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(if (args.isNotEmpty() && args[0] == "input") 7 else 5, TimeUnit.SECONDS)) throw IllegalStateException("ADB command timed out.")
        } catch (error: Exception) {
            process.destroyForcibly()
            throw error
        }
        val result = StringBuilder()
        BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (result.length >= 65536) break
                result.append(line).append('\n')
            }
        }
        if (process.exitValue() != 0) throw IllegalStateException(result.toString())
        return result.toString()
    }

}
