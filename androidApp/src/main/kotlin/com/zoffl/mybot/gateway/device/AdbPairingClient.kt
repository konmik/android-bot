package com.zoffl.mybot.gateway.device

import android.content.Context
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import io.github.muntashirakon.adb.PairingConnectionCtx
import javax.net.ssl.SSLContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class AdbPairingClient(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    suspend fun pair(pairingPort: Int, code: String): Result<Unit, String> = try {
        withContext(ioDispatcher) {
            val keys = AdbIdentityStore(context).load().getOrElse { return@withContext Result.Failure(it) }
            val pairing = PairingConnectionCtx("127.0.0.1", pairingPort, code.toByteArray(), keys.first, keys.second, "MyBot")
            val field = PairingConnectionCtx::class.java.getDeclaredField("mSslContext").apply { isAccessible = true }
            withTimeout(20.seconds) {
                field.set(pairing, pairingTlsContext(field.get(pairing) as SSLContext, currentCoroutineContext().job))
                val worker = scope.async {
                    try { pairing.start() }
                    finally { try { pairing.close() } catch (_: Exception) { } }
                }
                try { worker.await() }
                finally { worker.cancel() }
            }
            Result.Success(Unit)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(error.message ?: "Android debugging pairing failed.")
    }
}
