package com.zoffl.mybot.device

import android.content.ComponentName
import com.zoffl.mybot.result.fold
import android.annotation.SuppressLint
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import android.os.Process

class AdbInputProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    @SuppressLint("UseKtx")
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method == "recover" && Binder.getCallingUid() == Process.myUid()) {
            Handler(Looper.getMainLooper()).post {
                AdbInputLeases.recoverIfIdle {
                    val current = Settings.Secure.getString(context!!.contentResolver, "default_input_method")
                    val previous = context!!.getSharedPreferences("adb-input-recovery", 0).getString("previous", "")
                    val input = AdbInputMethod.active
                    if (input?.display?.displayId == 0 &&
                        ComponentName(context!!, AdbInputMethod::class.java).flattenToShortString() == current &&
                        previous!!.isNotEmpty() && previous != "null") {
                        try {
                            input.switchInputMethod(previous)
                        } catch (_: RuntimeException) {
                        }
                    }
                }
            }
            return Bundle()
        }
        if (Binder.getCallingUid() != 2000) throw SecurityException("Only Android shell can control the input method.")
        if (method == "generation") return Bundle().apply { putLong("generation", AdbInputMethod.generation.get()) }
        val recovery = context!!.getSharedPreferences("adb-input-recovery", 0)
        if (method == "prepare") {
            if (extras == null) return failure("Missing input recovery.")
            if (!recovery.edit().putString("previous", extras.getString("previous")).putString("enabled", extras.getString("enabled"))
                    .putInt("focusTask", extras.getInt("focusTask", -1)).putInt("controlledDisplay", extras.getInt("controlledDisplay", -1))
                    .putInt("controlledTask", extras.getInt("controlledTask", -1)).commit()) {
                return failure("Could not save input recovery.")
            }
            return Bundle()
        }
        if (method == "clear") {
            if (!recovery.edit().clear().commit()) return failure("Could not clear input recovery.")
            return Bundle()
        }
        if (method == "recovery") return Bundle().apply {
            putString("previous", recovery.getString("previous", ""))
            putString("enabled", recovery.getString("enabled", ""))
            putInt("focusTask", recovery.getInt("focusTask", -1))
            putInt("controlledDisplay", recovery.getInt("controlledDisplay", -1))
            putInt("controlledTask", recovery.getInt("controlledTask", -1))
        }
        if (method != "input" || extras == null) return failure("Invalid input request.")
        val task = FutureTask {
            val input = AdbInputMethod.active
            if (input != null) {
                if (extras.getString("operation") == "session") {
                    input.apply(extras).fold({ it }, { it }).apply { putLong("generation", AdbInputMethod.generation.get()) }
                } else {
                    AdbInputLeases.apply(extras.getString("inputOwner", "")!!, extras.getString("inputLease", "")!!) { input.apply(extras) }.fold({ it }, { it })
                }
            } else {
                Bundle().apply {
                    putString("error", "not_found")
                    putLong("generation", AdbInputMethod.generation.get())
                }
            }
        }
        Handler(Looper.getMainLooper()).post(task)
        try {
            return task.get(3, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            val cause = error.cause
            return failure(cause?.message ?: "Input action failed: $cause")
        } catch (error: TimeoutException) {
            task.cancel(false)
            return failure("Input action timed out.")
        } catch (error: InterruptedException) {
            task.cancel(false)
            Thread.currentThread().interrupt()
            return failure("Input action was interrupted.")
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
