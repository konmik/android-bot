package com.zoffl.mybot.gateway.device

import android.app.ActivityManager
import java.lang.reflect.Method
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult

class HiddenTasks private constructor(val service: Any, private val getTasks: Method, private val taskArguments: Array<Any?>) {
    fun tasks(): Result<List<ActivityManager.RunningTaskInfo>, DeviceError> = captureResult({ error -> DeviceError("adb_failed", error.message ?: "Android cannot report app task displays.") }) {
        val result = ArrayList<ActivityManager.RunningTaskInfo>()
        for (task in getTasks.invoke(service, *taskArguments) as List<*>) result.add(task as ActivityManager.RunningTaskInfo)
        result
    }

    fun displayId(task: ActivityManager.RunningTaskInfo): Result<Int, DeviceError> = captureResult({ error -> DeviceError("adb_failed", error.message ?: "Android cannot report the app display.") }) {
        task.javaClass.getField("displayId").getInt(task)
    }

    companion object {
        fun create(): Result<HiddenTasks, DeviceError> {
            try {
                val service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
                    ?: return Result.Failure(DeviceError("adb_failed", "Android cannot report app task displays."))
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
                    if (supported) return Result.Success(HiddenTasks(service, method, values))
                }
                return Result.Failure(DeviceError("adb_failed", "Android cannot report app task displays."))
            } catch (error: Exception) {
                return Result.Failure(DeviceError("adb_failed", error.message ?: "Android cannot report app task displays."))
            }
        }
    }
}
