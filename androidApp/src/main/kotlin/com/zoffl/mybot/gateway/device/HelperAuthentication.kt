package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

fun helperAuthenticationProof(secret: String, role: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest("mybot-device-control:$role:$secret".toByteArray(Charsets.US_ASCII))

fun authenticateHelper(socket: Socket, secret: String): Result<Unit, String> =
    captureResult("The Android debugging helper could not authenticate.") {
        val received = readHelperProof(socket).getOrElse { return Result.Failure(it) }
        if (!MessageDigest.isEqual(helperAuthenticationProof(secret, "helper"), received)) return Result.Failure("The Android debugging helper could not authenticate.")
        val output = socket.getOutputStream()
        output.write(helperAuthenticationProof(secret, "app"))
        output.flush()
    }

fun authenticateHelperApp(socket: Socket, secret: String): Result<Unit, String> =
    captureResult("The Android debugging app could not authenticate.") {
        val output = socket.getOutputStream()
        output.write(helperAuthenticationProof(secret, "helper"))
        output.flush()
        val received = readHelperProof(socket).getOrElse { return Result.Failure(it) }
        if (!MessageDigest.isEqual(helperAuthenticationProof(secret, "app"), received)) return Result.Failure("The Android debugging app could not authenticate.")
    }

private fun readHelperProof(socket: Socket): Result<ByteArray, String> = captureResult("Android debugging authentication failed.") {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(socket.soTimeout.toLong())
    val input = socket.getInputStream()
    val received = ByteArray(32)
    for (index in received.indices) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return Result.Failure("Android debugging authentication timed out.")
        socket.soTimeout = ((remaining + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
        val value = input.read()
        if (value < 0) return Result.Failure("Android debugging authentication was incomplete.")
        received[index] = value.toByte()
    }
    received
}
