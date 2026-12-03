package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.util.AppDispatchers
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private val IDLE_TIMEOUT = BuildConfig.CHAT_SESSION_IDLE_TIMEOUT_SECONDS.seconds

private class CollectorTracker {
    val collectors = MutableStateFlow(0)
    val touched = MutableStateFlow(0L)

    fun touch() {
        touched.update { it + 1 }
    }

    fun updateCollectors(delta: Int) {
        collectors.update { it + delta }
    }
}

private class SessionEntry(
    val session: ChatSession,
    val scope: CoroutineScope,
    val tracker: CollectorTracker,
)

class ChatSessionRepository(
    private val gateway: PiGateway,
    private val dispatchers: AppDispatchers,
) {
    private val sessions = ConcurrentHashMap<String, SessionEntry>()

    fun getOrCreate(project: String): ChatSession {
        var created: SessionEntry? = null
        val entry = sessions.compute(project) { _, existing ->
            if (existing != null) {
                created = null
                existing.tracker.touch()
                existing
            } else {
                val sessionScope = CoroutineScope(dispatchers.io + SupervisorJob())
                val tracker = CollectorTracker()
                val next = SessionEntry(
                    session = ChatSession(project, gateway, sessionScope, tracker::updateCollectors),
                    scope = sessionScope,
                    tracker = tracker,
                )
                created = next
                next
            }
        }!!
        created?.let { monitorIdleShutdown(project, it) }
        return entry.session
    }

    private fun monitorIdleShutdown(project: String, entry: SessionEntry) {
        entry.scope.launch {
            combine(entry.tracker.collectors, entry.tracker.touched) { count, touch -> count to touch }
                .collectLatest { (count, touch) ->
                    if (count == 0) {
                        delay(IDLE_TIMEOUT)
                        sessions.compute(project) { _, existing ->
                            if (existing === entry &&
                                existing.tracker.collectors.value == 0 &&
                                existing.tracker.touched.value == touch
                            ) {
                                entry.scope.cancel()
                                null
                            } else {
                                existing
                            }
                        }
                    }
                }
        }
    }
}
