package com.zoffl.mybot.gateway.schedule

import android.app.Application
import android.util.AtomicFile
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.writeAtomically
import java.io.File

class ScheduledTaskStore(app: Application) {
    private val file = AtomicFile(File(app.filesDir, "scheduled-tasks.json"))

    fun load(): Result<List<ScheduledTask>, String> = captureResult({ it.message ?: "Could not read scheduled tasks." }) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) file.openRead().use {
            appJson.decodeFromString<List<ScheduledTask>>(it.readBytes().toString(Charsets.UTF_8))
        } else emptyList()
    }

    fun save(tasks: List<ScheduledTask>): Result<Unit, String> =
        file.writeAtomically({ it.message ?: "Could not save scheduled tasks." }) { output ->
            output.write(appJson.encodeToString(tasks).toByteArray())
        }
}
