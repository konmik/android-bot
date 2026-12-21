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
        startVisibleActivityBlocking(intent)
    }

    private fun startVisibleActivityBlocking(intent: Intent): Result<Unit, DeviceError> = try {
        val result = invokeStartActivityAsUser(intent)
        interpretStartActivityResult(result)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        intentFailedError(unwrapInvocationCause(error))
    }

    private fun invokeStartActivityAsUser(intent: Intent): Int {
        val options = ActivityOptions.makeBasic().apply { launchDisplayId = 0 }
        return Class.forName("android.app.IActivityTaskManager").getMethod(
            "startActivityAsUser",
            Class.forName("android.app.IApplicationThread"), String::class.java, String::class.java, Intent::class.java, String::class.java,
            IBinder::class.java, String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Class.forName("android.app.ProfilerInfo"), Bundle::class.java, Int::class.javaPrimitiveType,
        ).invoke(service, null, "com.android.shell", null, intent, intent.type, null, null, 0, 0, null, options.toBundle(), Process.myUid() / 100000) as Int
    }

    private fun interpretStartActivityResult(result: Int): Result<Unit, DeviceError> =
        if (result < 0) Result.Failure(DeviceError("intent_failed", "Android rejected the intent with result $result"))
        else Result.Success(Unit)

    private fun unwrapInvocationCause(error: Throwable): Throwable {
        var cause = error
        var next = invocationCauseOrNull(cause)
        while (next != null) {
            cause = next
            next = invocationCauseOrNull(cause)
        }
        return cause
    }

    private fun invocationCauseOrNull(error: Throwable): Throwable? =
        if (error is InvocationTargetException) error.cause else null

    private fun intentFailedError(cause: Throwable): Result<Unit, DeviceError> =
        Result.Failure(DeviceError("intent_failed", cause.message ?: cause.toString()))

    companion object {
        suspend fun create(ioDispatcher: CoroutineDispatcher): Result<HiddenTasks, DeviceError> = withContext(ioDispatcher) {
            createBlocking(ioDispatcher)
        }

        private fun createBlocking(ioDispatcher: CoroutineDispatcher): Result<HiddenTasks, DeviceError> = try {
            val service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
                ?: return Result.Failure(DeviceError("adb_failed", "Android cannot report app task displays."))
            val binding = findGetTasksMethod()
                ?: return Result.Failure(DeviceError("adb_failed", "Android cannot report app task displays."))
            Result.Success(HiddenTasks(service, binding.first, binding.second, ioDispatcher))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(DeviceError("adb_failed", error.message ?: "Android cannot report app task displays."))
        }

        private fun findGetTasksMethod(): Pair<Method, Array<Any?>>? {
            for (method in Class.forName("android.app.IActivityTaskManager").methods) {
                if (method.name != "getTasks") continue
                val values = buildTaskArguments(method.parameterTypes) ?: continue
                return method to values
            }
            return null
        }

        private fun buildTaskArguments(types: Array<Class<*>>): Array<Any?>? {
            if (!startsWithIntParameter(types)) return null
            return fillTaskArguments(types)
        }

        private fun startsWithIntParameter(types: Array<Class<*>>): Boolean {
            if (types.isEmpty()) return false
            return types[0] == Int::class.javaPrimitiveType
        }

        private fun fillTaskArguments(types: Array<Class<*>>): Array<Any?>? {
            val values = arrayOfNulls<Any>(types.size)
            values[0] = 200
            for (i in 1 until types.size) {
                values[i] = defaultTaskArgument(types[i]) ?: return null
            }
            return values
        }

        private fun defaultTaskArgument(type: Class<*>): Any? = when (type) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> -1
            else -> null
        }
    }
}
