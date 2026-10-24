package com.zoffl.mybot;

import android.app.Application;
import com.zoffl.mybot.runtime.AgentEnvironment;
import com.zoffl.mybot.runtime.AgentEnvironmentKt;
import com.zoffl.mybot.chat.ConversationSession;
import kotlin.Unit;
import kotlin.coroutines.Continuation;

final class PiRuntimeTestBridge {
    static Object openShell(Application application, String command, String owner, Continuation<? super Process> continuation) {
        return new AgentEnvironment(application).openShell("/workspace", command, owner, continuation);
    }

    static Object awaitClosed(ConversationSession session, String sessionId, Continuation<? super Unit> continuation) {
        return session.awaitClosed$App_shared(sessionId, continuation);
    }

    static void stopProcess(Process process) {
        AgentEnvironmentKt.stopAgentProcess(process);
    }
}
