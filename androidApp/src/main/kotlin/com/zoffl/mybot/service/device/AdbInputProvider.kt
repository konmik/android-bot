package com.zoffl.mybot.service.device

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.hardware.HardwareBuffer
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.zoffl.mybot.gateway.device.AdbInputRecoveryStore
import com.zoffl.mybot.gateway.device.PreviewSurfaceGateway
import com.zoffl.mybot.stateful.device.AdbInputCommand
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputReply
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.isInputLeasesIdle
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class AdbInputProvider(
    private val inputSession: Lazy<AdbInputSession>,
    private val inputLeases: Lazy<AdbInputLeases>,
    private val recoveryStore: Lazy<AdbInputRecoveryStore>,
    private val dispatchers: Lazy<AppDispatchers>,
    private val previewSurface: Lazy<PreviewSurfaceGateway>,
) : ContentProvider() {
    constructor(
        session: AdbInputSession,
        leases: AdbInputLeases,
        store: AdbInputRecoveryStore,
        dispatchers: AppDispatchers,
        previewSurface: PreviewSurfaceGateway,
    ) : this(lazyOf(session), lazyOf(leases), lazyOf(store), lazyOf(dispatchers), lazyOf(previewSurface))

    private val scope by lazy { CoroutineScope(SupervisorJob() + dispatchers.value.io) }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method == "recover" && Binder.getCallingUid() == Process.myUid()) {
            scope.launch {
                if (isInputLeasesIdle(inputLeases.value.state.value)) {
                    val store = recoveryStore.value
                    val current = store.currentDefaultIme().getOrElse { return@launch }
                    val saved = store.read().getOrElse { return@launch }
                    if (current == store.expectedImeComponent() && saved.previous.isNotEmpty() && saved.previous != "null") {
                        inputSession.value.requestRecovery(saved.previous)
                    }
                }
            }
            return Bundle()
        }
        if (Binder.getCallingUid() != 2000) throw SecurityException("Only Android shell can control the input method.")
        if (method == "preview-frame") {
            val buffer = extras?.getParcelable("buffer", HardwareBuffer::class.java)
                ?: return Bundle().apply { putBoolean("rendered", false) }
            val rendered = try {
                previewSurface.value.renderHardwareBuffer(buffer)
            } finally {
                buffer.close()
            }
            return Bundle().apply { putBoolean("rendered", rendered) }
        }
        if (Thread.currentThread().isInterrupted) return failure("Input action was interrupted.")
        return try {
            runBlocking(dispatchers.value.io) {
                try {
                    withTimeout(3.seconds) { handleShellCall(method, extras) }
                } catch (_: TimeoutCancellationException) {
                    failure("Input action timed out.")
                } catch (error: Exception) {
                    failure(error.message ?: "Input action failed.")
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failure("Input action was interrupted.")
        }
    }

    private suspend fun handleShellCall(method: String, extras: Bundle?): Bundle {
        return when (method) {
            "generation" -> Bundle().apply { putLong("generation", inputSession.value.state.value.generation) }
            "prepare" -> {
                if (extras == null) return failure("Missing input recovery.")
                recoveryStore.value.save(extras.getString("previous"), extras.getString("enabled")).handleFailure { return failure(it) }
                Bundle()
            }
            "clear" -> {
                recoveryStore.value.clear().handleFailure { return failure(it) }
                Bundle()
            }
            "recovery" -> when (val record = recoveryStore.value.read()) {
                is Result.Failure -> failure(record.error)
                is Result.Success -> Bundle().apply {
                    putString("previous", record.value.previous)
                    putString("enabled", record.value.enabled)
                }
            }
            "input" -> {
                if (extras == null) return failure("Invalid input request.")
                val owner = extras.getString("inputOwner", "").orEmpty()
                val token = extras.getString("inputLease", "").orEmpty()
                val command = decodeCommand(extras) ?: return failure("Invalid input request.")
                encodeReply(inputSession.value.execute(owner, token, command))
            }
            else -> failure("Invalid input request.")
        }
    }

    private fun decodeCommand(extras: Bundle): AdbInputCommand? {
        val pkg = extras.getString("package").orEmpty()
        val displayId = extras.getInt("displayId")
        return when (extras.getString("operation")) {
            "session" -> AdbInputCommand.Session(pkg, displayId, extras.getLong("afterSession", -1L))
            "type" -> AdbInputCommand.Type(pkg, displayId, extras.getLong("session", -1L), extras.getString("value", "").orEmpty())
            "editor-action" -> AdbInputCommand.EditorAction(pkg, displayId, extras.getLong("session", -1L))
            else -> null
        }
    }

    private fun encodeReply(reply: AdbInputReply): Bundle = Bundle().apply {
        putLong("generation", reply.generation)
        when (reply) {
            is AdbInputReply.Session -> putLong("session", reply.session)
            is AdbInputReply.Performed -> Unit
            is AdbInputReply.Failed -> {
                putString("error", reply.error)
                reply.inputStarted?.let { putBoolean("inputStarted", it) }
                reply.hasConnection?.let { putBoolean("hasConnection", it) }
                reply.inputType?.let { putInt("inputType", it) }
                reply.packageName?.let { putString("package", it) }
                reply.displayId?.let { putInt("displayId", it) }
            }
        }
    }

    private fun failure(message: String) = Bundle().apply { putString("error", message) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        throw UnsupportedOperationException()

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
