package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

fun helperAuthenticationProof(secret: String, role: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest("com.zoffl.android.bot.device-control:$role:$secret".toByteArray(Charsets.US_ASCII))

suspend fun authenticateHelper(socket: Socket, secret: String, ioDispatcher: CoroutineDispatcher): Result<Unit, String> =
    withContext(ioDispatcher) {
        captureResult("The Android debugging helper could not authenticate.") {
            val received = readHelperProof(socket).getOrElse { return@withContext Result.Failure(it) }
            if (!MessageDigest.isEqual(helperAuthenticationProof(secret, "helper"), received)) {
                return@withContext Result.Failure("The Android debugging helper could not authenticate.")
            }
            val output = socket.getOutputStream()
            output.write(helperAuthenticationProof(secret, "app"))
            output.flush()
        }
    }

suspend fun authenticateHelperApp(socket: Socket, secret: String, ioDispatcher: CoroutineDispatcher): Result<Unit, String> =
    withContext(ioDispatcher) {
        captureResult("The Android debugging app could not authenticate.") {
            val output = socket.getOutputStream()
            output.write(helperAuthenticationProof(secret, "helper"))
            output.flush()
            val received = readHelperProof(socket).getOrElse { return@withContext Result.Failure(it) }
            if (!MessageDigest.isEqual(helperAuthenticationProof(secret, "app"), received)) {
                return@withContext Result.Failure("The Android debugging app could not authenticate.")
            }
        }
    }

private suspend fun readHelperProof(socket: Socket): Result<ByteArray, String> = captureResult("Android debugging authentication failed.") {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(socket.soTimeout.toLong())
    val input = socket.getInputStream()
    val received = ByteArray(32)
    for (index in received.indices) {
        currentCoroutineContext().ensureActive()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return Result.Failure("Android debugging authentication timed out.")
        socket.soTimeout = ((remaining + 999_999) / 1_000_000).toInt().coerceAtLeast(1)
        val value = input.read()
        if (value < 0) return Result.Failure("Android debugging authentication was incomplete.")
        received[index] = value.toByte()
    }
    received
}
