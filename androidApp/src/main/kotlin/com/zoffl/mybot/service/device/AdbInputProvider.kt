package com.zoffl.mybot.device

import android.content.ComponentName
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
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.storage.commitChanges
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession

class AdbInputProvider(
    private val inputSession: () -> AdbInputSession,
    private val inputLeases: () -> AdbInputLeases,
) : ContentProvider() {
    private val initializeInput = FutureTask { inputSession() }

    override fun onCreate(): Boolean {
        Handler(Looper.getMainLooper()).post(initializeInput)
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method == "recover" && Binder.getCallingUid() == Process.myUid()) {
            Handler(Looper.getMainLooper()).post {
                inputLeases().recoverIfIdle {
                    val current = Settings.Secure.getString(context!!.contentResolver, "default_input_method")
                    val previous = context!!.getSharedPreferences("adb-input-recovery", 0).getString("previous", "")
                    inputSession().recover(previous!!, current, ComponentName(context!!, AdbInputMethod::class.java).flattenToShortString())
                }
            }
            return Bundle()
        }
        if (Binder.getCallingUid() != 2000) throw SecurityException("Only Android shell can control the input method.")
        if (method == "generation") {
            val session = await(initializeInput).getOrElse { return it }
            return Bundle().apply { putLong("generation", session.state.value.generation) }
        }
        val recovery = context!!.getSharedPreferences("adb-input-recovery", 0)
        if (method == "prepare") {
            if (extras == null) return failure("Missing input recovery.")
            recovery.commitChanges("Could not save input recovery.") {
                putString("previous", extras.getString("previous"))
                putString("enabled", extras.getString("enabled"))
                putInt("focusTask", extras.getInt("focusTask", -1))
                putInt("controlledDisplay", extras.getInt("controlledDisplay", -1))
                putInt("controlledTask", extras.getInt("controlledTask", -1))
            }.handleFailure { return failure(it) }
            return Bundle()
        }
        if (method == "clear") {
            recovery.commitChanges("Could not clear input recovery.") { clear() }
                .handleFailure { return failure(it) }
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
        return onMainThread { inputSession().apply(extras) }
    }

    private fun onMainThread(action: () -> Bundle): Bundle {
        val task = FutureTask { action() }
        Handler(Looper.getMainLooper()).post(task)
        return await(task).getOrElse { error -> task.cancel(false); error }
    }

    private fun <T> await(task: FutureTask<T>): Result<T, Bundle> {
        try {
            return Result.Success(task.get(3, TimeUnit.SECONDS))
        } catch (error: ExecutionException) {
            val cause = error.cause
            return Result.Failure(failure(cause?.message ?: "Input action failed: $cause"))
        } catch (error: TimeoutException) {
            return Result.Failure(failure("Input action timed out."))
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            return Result.Failure(failure("Input action was interrupted."))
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
