package com.zoffl.mybot.gateway.device

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

data class RunningTaskSummary(val taskId: Int, val displayId: Int, val topPackageName: String?, val topClassName: String?)

class HiddenTasks private constructor(
    private val service: Any,
    private val getTasks: Method,
    private val taskArguments: Array<Any?>,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun tasks(): Result<List<RunningTaskSummary>, DeviceError> = withContext(ioDispatcher) {
        captureResult({ error -> DeviceError("adb_failed", error.message ?: "Android cannot report app task displays.") }) {
            val result = ArrayList<RunningTaskSummary>()
            for (raw in getTasks.invoke(service, *taskArguments) as List<*>) {
                val task = raw as ActivityManager.RunningTaskInfo
                val displayId = task.javaClass.getField("displayId").getInt(task)
                result.add(RunningTaskSummary(task.taskId, displayId, task.topActivity?.packageName, task.topActivity?.className))
            }
            result
        }
    }

    suspend fun startVisibleActivity(intent: Intent): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        try {
            val options = ActivityOptions.makeBasic().apply { launchDisplayId = 0 }
            val result = Class.forName("android.app.IActivityTaskManager").getMethod(
                "startActivityAsUser",
                Class.forName("android.app.IApplicationThread"), String::class.java, String::class.java, Intent::class.java, String::class.java,
                IBinder::class.java, String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Class.forName("android.app.ProfilerInfo"), Bundle::class.java, Int::class.javaPrimitiveType,
            ).invoke(service, null, "com.android.shell", null, intent, intent.type, null, null, 0, 0, null, options.toBundle(), Process.myUid() / 100000) as Int
            if (result < 0) Result.Failure(DeviceError("intent_failed", "Android rejected the intent with result $result"))
            else Result.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            var cause: Throwable = error
            while (cause is InvocationTargetException && cause.cause != null) cause = cause.cause!!
            Result.Failure(DeviceError("intent_failed", cause.message ?: cause.toString()))
        }
    }

    companion object {
        suspend fun create(ioDispatcher: CoroutineDispatcher): Result<HiddenTasks, DeviceError> = withContext(ioDispatcher) {
            try {
                val service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
                    ?: return@withContext Result.Failure(DeviceError("adb_failed", "Android cannot report app task displays."))
                for (method in Class.forName("android.app.IActivityTaskManager").methods) {
                    if (method.name != "getTasks") continue
                    val types = method.parameterTypes
                    if (types.isEmpty() || types[0] != Int::class.javaPrimitiveType) continue
                    val values = arrayOfNulls<Any>(types.size)
                    values[0] = 200
                    var supported = true
                    for (i in 1 until types.size) {
                        if (types[i] == Boolean::class.javaPrimitiveType) values[i] = false
                        else if (types[i] == Int::class.javaPrimitiveType) values[i] = -1
                        else supported = false
                    }
                    if (supported) return@withContext Result.Success(HiddenTasks(service, method, values, ioDispatcher))
                }
                Result.Failure(DeviceError("adb_failed", "Android cannot report app task displays."))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.Failure(DeviceError("adb_failed", error.message ?: "Android cannot report app task displays."))
            }
        }
    }
}
