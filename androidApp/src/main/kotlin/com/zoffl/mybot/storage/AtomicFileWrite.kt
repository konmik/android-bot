package com.zoffl.mybot.storage

import android.util.AtomicFile
import android.util.Log
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import java.io.FileOutputStream
import kotlin.coroutines.cancellation.CancellationException

fun AtomicFile.writeAtomically(
    mapError: (Exception) -> String,
    writer: (FileOutputStream) -> Unit,
): Result<Unit, String> {
    var stream: FileOutputStream? = null
    var committed = false
    var completedNormally = false
    try {
        val result = captureResult(mapError) {
            val opened = startWrite()
            stream = opened
            writer(opened)
            finishWrite(opened)
            committed = true
        }
        completedNormally = true
        return result
    } finally {
        rollbackUnlessCommitted(stream, committed, completedNormally)
    }
}

private fun AtomicFile.rollbackUnlessCommitted(stream: FileOutputStream?, committed: Boolean, completedNormally: Boolean) {
    if (committed) return
    try {
        failWrite(stream)
    } catch (failure: CancellationException) {
        if (completedNormally) throw failure
        Log.w("AtomicFileWrite", "Could not roll back an incomplete write.", failure)
    } catch (failure: Error) {
        if (completedNormally) throw failure
        Log.w("AtomicFileWrite", "Could not roll back an incomplete write.", failure)
    } catch (failure: Throwable) {
        if (completedNormally && failure !is Exception) throw failure
        Log.w("AtomicFileWrite", "Could not roll back an incomplete write.", failure)
    }
}
