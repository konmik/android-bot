package com.zoffl.mybot;

import android.app.Application;
import com.zoffl.mybot.runtime.AgentEnvironment;
import kotlin.coroutines.Continuation;

final class PiRuntimeTestBridge {
    static Object openShell(Application application, String command, String owner, Continuation<? super Process> continuation) {
        return new AgentEnvironment(application).openShell("/workspace", command, owner, continuation);
    }
}
