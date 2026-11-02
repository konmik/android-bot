package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.result.Result
import java.io.Reader

fun readBoundedLine(reader: Reader, maximumChars: Int, overflowError: DeviceError): Result<String?, DeviceError> {
    val line = StringBuilder()
    while (true) {
        val value = reader.read()
        if (value == -1) return Result.Success(line.toString().takeIf { it.isNotEmpty() })
        if (value == '\n'.code) return Result.Success(line.toString())
        if (line.length >= maximumChars) return Result.Failure(overflowError)
        if (value != '\r'.code) line.append(value.toChar())
    }
}
