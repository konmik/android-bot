package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.closeQuietly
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
    authenticatePeer(socket, secret, ioDispatcher, sendFirst = false, "app", "helper", "The Android debugging helper could not authenticate.")

suspend fun authenticateAppAsHelper(socket: Socket, secret: String, ioDispatcher: CoroutineDispatcher): Result<Unit, String> =
    authenticatePeer(socket, secret, ioDispatcher, sendFirst = true, "helper", "app", "The Android debugging app could not authenticate.")

private suspend fun authenticatePeer(
    socket: Socket,
    secret: String,
    ioDispatcher: CoroutineDispatcher,
    sendFirst: Boolean,
    sendRole: String,
    expectRole: String,
    failureMessage: String,
): Result<Unit, String> = withContext(ioDispatcher) {
    withCancellationAbort(socket::closeQuietly) {
        exchangeHelperProofs(socket, secret, sendFirst, sendRole, expectRole, failureMessage)
    }
}

private suspend fun exchangeHelperProofs(
    socket: Socket,
    secret: String,
    sendFirst: Boolean,
    sendRole: String,
    expectRole: String,
    failureMessage: String,
): Result<Unit, String> = captureResult(failureMessage) {
    if (sendFirst) writeHelperProof(socket, secret, sendRole)
    val verified = verifyHelperProof(socket, secret, expectRole, failureMessage)
    if (verified is Result.Failure) return verified
    if (!sendFirst) writeHelperProof(socket, secret, sendRole)
}

private fun writeHelperProof(socket: Socket, secret: String, role: String) {
    val output = socket.getOutputStream()
    output.write(helperAuthenticationProof(secret, role))
    output.flush()
}

private suspend fun verifyHelperProof(
    socket: Socket,
    secret: String,
    role: String,
    failureMessage: String,
): Result<Unit, String> {
    val received = readHelperProof(socket).getOrElse { return Result.Failure(it) }
    return if (MessageDigest.isEqual(helperAuthenticationProof(secret, role), received)) Result.Success(Unit)
    else Result.Failure(failureMessage)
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
        val byteRead = input.read()
        currentCoroutineContext().ensureActive()
        if (byteRead < 0) return Result.Failure("Android debugging authentication was incomplete.")
        received[index] = byteRead.toByte()
    }
    received
}
