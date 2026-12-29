package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

data class RunningTaskSummary(
    val taskId: Int,
    val displayId: Int,
    val topActivity: ComponentName?,
    val baseActivity: ComponentName? = null,
    val origActivity: ComponentName? = null,
)

@SuppressLint("PrivateApi")
class HiddenTasks private constructor(
    private val service: Any,
    private val getTasks: Method,
    private val taskArguments: Array<Any?>,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val taskManagerClass: Class<*> = Class.forName("android.app.IActivityTaskManager")

    suspend fun tasks(): Result<List<RunningTaskSummary>, DeviceError> = withContext(ioDispatcher) {
        tasksBlocking()
    }

    suspend fun startVisibleActivity(intent: Intent): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        startActivityBlocking(intent, 0, null)
    }

    suspend fun startActivityInTask(intent: Intent, displayId: Int, taskId: Int): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        startActivityBlocking(intent, displayId, taskId)
    }

    suspend fun moveTaskToFront(taskId: Int, displayId: Int): Result<Unit, DeviceError> = withContext(ioDispatcher) {
        invokeTaskManager("intent_failed") {
            val options = ActivityOptions.makeBasic().apply { launchDisplayId = displayId }
            taskManagerClass.getMethod(
                "moveTaskToFront",
                Class.forName("android.app.IApplicationThread"),
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Bundle::class.java,
            ).invoke(service, null, "com.android.shell", taskId, 0, options.toBundle())
            Result.Success(Unit)
        }
    }

    fun removeTasksOnDisplay(targetDisplayId: Int) {
        val current = tasksBlocking()
        if (current !is Result.Success) return
        val removeTask = captureResult({}) { taskManagerClass.getMethod("removeTask", Int::class.javaPrimitiveType) }
        if (removeTask !is Result.Success) return
        for ((taskId, displayId) in current.value) {
            if (displayId == targetDisplayId) {
                captureResult({}) { removeTask.value.invoke(service, taskId) }
            }
        }
    }

    private fun tasksBlocking(): Result<List<RunningTaskSummary>, DeviceError> =
        captureResult({ error -> DeviceError("adb_failed", error.message ?: "Android cannot report app task displays.") }) {
            val result = ArrayList<RunningTaskSummary>()
            for (raw in getTasks.invoke(service, *taskArguments) as List<*>) {
                val task = raw as ActivityManager.RunningTaskInfo
                val displayId = task.javaClass.getField("displayId").getInt(task)
                result.add(RunningTaskSummary(task.taskId, displayId, task.topActivity, task.baseActivity, task.origActivity))
            }
            result
        }

    private fun startActivityBlocking(intent: Intent, displayId: Int, taskId: Int?): Result<Unit, DeviceError> =
        invokeTaskManager("intent_failed") {
            val result = invokeStartActivityAsUser(intent, buildLaunchOptions(displayId, taskId))
            if (result < 0) Result.Failure(DeviceError("intent_failed", "Android rejected the intent with result $result"))
            else Result.Success(Unit)
        }

    private fun <T> invokeTaskManager(errorCode: String, block: () -> Result<T, DeviceError>): Result<T, DeviceError> = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val cause = unwrapInvocationCause(error)
        Result.Failure(DeviceError(errorCode, cause.message ?: cause.toString()))
    }

    private fun buildLaunchOptions(displayId: Int, taskId: Int?): Bundle {
        val options = ActivityOptions.makeBasic().apply { launchDisplayId = displayId }
        if (taskId != null) {
            ActivityOptions::class.java.getMethod("setLaunchTaskId", Int::class.javaPrimitiveType)
                .invoke(options, taskId)
        }
        return options.toBundle()
    }

    private fun invokeStartActivityAsUser(intent: Intent, options: Bundle): Int =
        taskManagerClass.getMethod(
            "startActivityAsUser",
            Class.forName("android.app.IApplicationThread"), String::class.java, String::class.java, Intent::class.java, String::class.java,
            IBinder::class.java, String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Class.forName("android.app.ProfilerInfo"), Bundle::class.java, Int::class.javaPrimitiveType,
        ).invoke(service, null, "com.android.shell", null, intent, intent.type, null, null, 0, 0, null, options, Process.myUid() / 100000) as Int

    private fun unwrapInvocationCause(error: Throwable): Throwable {
        var cause = error
        while (cause is InvocationTargetException) {
            cause = cause.cause ?: break
        }
        return cause
    }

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

        private fun startsWithIntParameter(types: Array<Class<*>>): Boolean =
            types.isNotEmpty() && types[0] == Int::class.javaPrimitiveType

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
