package com.zoffl.mybot.device

import android.app.ActivityManager
import java.lang.reflect.Method

internal class HiddenTasks {
    val service: Any
    private lateinit var getTasks: Method
    private lateinit var taskArguments: Array<Any?>

    init {
        service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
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
            if (supported) {
                getTasks = method
                taskArguments = values
                break
            }
        }
        if (!::getTasks.isInitialized) throw IllegalStateException("Android cannot report app task displays.")
    }

    fun tasks(): List<ActivityManager.RunningTaskInfo> {
        val result = ArrayList<ActivityManager.RunningTaskInfo>()
        for (task in getTasks.invoke(service, *taskArguments) as List<*>) {
            result.add(task as ActivityManager.RunningTaskInfo)
        }
        return result
    }

    fun displayId(task: ActivityManager.RunningTaskInfo): Int = task.javaClass.getField("displayId").getInt(task)

}
