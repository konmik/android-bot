package com.zoffl.android.bot.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class LatestJobRunner(private val scope: CoroutineScope) {
    private val lock = Any()
    private var activeJob: Job? = null

    fun launch(block: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        val previous = synchronized(lock) {
            val old = activeJob
            activeJob = job
            old
        }
        previous?.cancel()
        job.start()
    }
}
