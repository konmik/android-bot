package com.zoffl.mybot.runtime

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class AgentConnection(
    val input: InputStream,
    val output: OutputStream,
    val errors: InputStream?,
    private val shutdown: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean()

    override fun close() {
        if (closed.compareAndSet(false, true)) shutdown()
    }
}
