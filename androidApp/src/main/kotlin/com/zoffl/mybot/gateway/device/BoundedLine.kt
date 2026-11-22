package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import java.io.Reader

fun readBoundedLine(reader: Reader, maximumChars: Int, overflowError: DeviceError): Result<String?, DeviceError> {
    val line = StringBuilder()
    while (true) {
        val value = reader.read()
        if (value == -1) return Result.Success(line.toString().takeIf { it.isNotEmpty() })
        if (value == '\n'.code) return Result.Success(line.toString())
        if (value == '\r'.code) continue
        if (line.length >= maximumChars) {
            do { val remaining = reader.read() } while (remaining != -1 && remaining != '\n'.code)
            return Result.Failure(overflowError)
        }
        line.append(value.toChar())
    }
}
