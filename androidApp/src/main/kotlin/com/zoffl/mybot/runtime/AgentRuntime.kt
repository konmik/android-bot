package com.zoffl.mybot.runtime

import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.serialization.appJson
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.zoffl.mybot.device.DisplayPolicy
import java.io.IOException

class AgentRuntime(private val child: Process) {
    private class Session(val owner: String, val input: EventInput = EventInput(), val closed: CompletableDeferred<Unit> = CompletableDeferred())

    private val sessions = mutableMapOf<String, Session>()
    private var accepting = true
    private var owners = 0

    init {
        Thread({
            try {
                child.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val envelope = appJson.parseToJsonElement(line).jsonObject
                        val id = envelope["sessionId"]?.jsonPrimitive?.content
                        val event = envelope.getValue("event").jsonObject
                        synchronized(this) {
                            val session = sessions[id]
                            if (event["type"]?.jsonPrimitive?.content == "closed") {
                                if (session != null) {
                                    sessions.remove(id)
                                    session.input.finish()
                                    DeviceControl.unregister(session.owner)
                                    reservations.remove(id, session)
                                    session.closed.complete(Unit)
                                }
                                stopIfEmpty()
                            } else session?.input?.offer(event.toString() + "\n")
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                synchronized(this) {
                    accepting = false
                    for (session in sessions.values) {
                        session.input.offer("{\"type\":\"fatal\",\"error\":\"The shared agent process stopped.\"}\n")
                        session.input.finish()
                        DeviceControl.unregister(session.owner)
                    }
                }
                stopAgentProcess(child)
                synchronized(this) {
                    for ((id, session) in sessions) {
                        reservations.remove(id, session)
                        session.closed.complete(Unit)
                    }
                    sessions.clear()
                }
            }
        }, "pi-host-events").start()
        Thread({ runCatching { child.errorStream.use { input ->
            input.copyTo(OutputStream.nullOutputStream())
        } } }, "pi-host-errors").start()
    }

    @Synchronized
    fun isAccepting(): Boolean = accepting && child.isAlive

    @Synchronized
    fun closeIfUnused() = stopIfEmpty()

    @Synchronized
    fun retain(): AutoCloseable {
        check(isAccepting()) { "The shared agent process is closing." }
        owners++
        var released = false
        return AutoCloseable {
            synchronized(this) {
                if (!released) {
                    released = true
                    owners--
                    stopIfEmpty(force = sessions.values.all { it.input.isFinished })
                }
            }
        }
    }

    @Synchronized
    fun open(sessionId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy, settings: Boolean = false): AgentConnection {
        check(isAccepting()) { "The shared agent process is closing." }
        check(sessionId !in sessions) { "This conversation is already running or closing." }
        val session = Session(owner)
        check(reservations.putIfAbsent(sessionId, session) == null) { "This conversation is already running or closing." }
        sessions[sessionId] = session
        try {
            write(buildJsonObject {
                put("type", "open")
                put("sessionId", sessionId)
                put("cwd", cwd)
                put("deviceOwner", owner)
                put("displayPolicy", displayPolicy.name)
                put("settings", settings)
            })
        } catch (error: Exception) {
            sessions.remove(sessionId)
            reservations.remove(sessionId, session)
            session.closed.complete(Unit)
            DeviceControl.unregister(owner)
            stopIfEmpty()
            throw error
        }
        val output = object : OutputStream() {
            private val pending = ByteArrayOutputStream()
            private var closed = false

            @Synchronized
            override fun write(value: Int) {
                check(!closed) { "The session is closed." }
                if (value == 10) {
                    val command = appJson.parseToJsonElement(pending.toString("UTF-8"))
                    pending.reset()
                    synchronized(this@AgentRuntime) {
                        check(sessions[sessionId] === session && accepting) { "The session is closed." }
                        this@AgentRuntime.write(buildJsonObject {
                            put("type", "command")
                            put("sessionId", sessionId)
                            put("command", command)
                        })
                    }
                } else pending.write(value)
            }

            @Synchronized
            override fun close() {
                closed = true
                pending.reset()
            }
        }
        return AgentConnection(session.input, output, null) {
            output.close()
            synchronized(this) {
                session.input.finish()
                DeviceControl.unregister(owner)
                if (sessions[sessionId] === session && accepting) {
                    runCatching { write(buildJsonObject { put("type", "close"); put("sessionId", sessionId) }) }
                    if (sessions.values.all { it.input.isFinished }) stopIfEmpty(force = true)
                }
            }
        }
    }

    private fun write(value: JsonObject) {
        try {
            child.outputStream.write((value.toString() + "\n").toByteArray(Charsets.UTF_8))
            child.outputStream.flush()
        } catch (error: IOException) {
            accepting = false
            Thread({ stopAgentProcess(child) }, "pi-host-failed").start()
            throw error
        }
    }

    private fun stopIfEmpty(force: Boolean = false) {
        if (!accepting || owners > 0 || (!force && sessions.isNotEmpty())) return
        accepting = false
        runCatching { child.outputStream.close() }
        Thread({ if (!child.waitFor(7, TimeUnit.SECONDS)) stopAgentProcess(child) }, "pi-host-stop").start()
    }

    private class EventInput : InputStream() {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private var current = byteArrayOf()
        private var position = 0
        @Volatile var isFinished = false
            private set

        fun offer(line: String) {
            if (!isFinished) queue.offer(line.toByteArray(Charsets.UTF_8))
        }

        fun finish() {
            if (!isFinished) {
                isFinished = true
                queue.offer(byteArrayOf())
            }
        }

        override fun read(): Int {
            while (position == current.size) {
                if (isFinished && queue.isEmpty()) return -1
                current = queue.take()
                position = 0
                if (current.isEmpty()) return -1
            }
            return current[position++].toInt() and 255
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val first = read()
            if (first == -1) return -1
            bytes[offset] = first.toByte()
            val copied = minOf(length - 1, current.size - position)
            current.copyInto(bytes, offset + 1, position, position + copied)
            position += copied
            return copied + 1
        }

        override fun close() = finish()
    }

    companion object {
        private val reservations = ConcurrentHashMap<String, Session>()

        fun hasClosingSessions(): Boolean = reservations.values.any { it.input.isFinished }

        suspend fun awaitAvailable(sessionId: String) {
            val session = reservations[sessionId] ?: return
            check(session.input.isFinished) { "This conversation is already running." }
            session.closed.await()
        }
    }
}
