package com.zoffl.tools;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.NullMarked;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;

@NullMarked
public final class TestTimeout implements TestExecutionListener {
    private final long timeoutMillis = Long.parseLong(System.getProperty("localTestTimeoutMillis"));
    private final Timer timer = new Timer("test-timeout", true);
    private final Map<TestIdentifier, TimerTask> deadlines = new ConcurrentHashMap<>();

    @Override
    public void executionStarted(TestIdentifier test) {
        if (!test.isTest()) return;
        TimerTask deadline = new TimerTask() {
            @Override
            public void run() {
                if (!deadlines.remove(test, this)) return;
                try {
                    PrintStream error = new PrintStream(new FileOutputStream(FileDescriptor.err), true);
                    error.println("Test timed out after " + timeoutMillis + " ms: " + test.getUniqueId());
                } finally {
                    Runtime.getRuntime().halt(1);
                }
            }
        };
        deadlines.put(test, deadline);
        timer.schedule(deadline, timeoutMillis);
    }

    @Override
    public void executionFinished(TestIdentifier test, TestExecutionResult result) {
        TimerTask deadline = deadlines.remove(test);
        if (deadline != null) deadline.cancel();
    }
}
