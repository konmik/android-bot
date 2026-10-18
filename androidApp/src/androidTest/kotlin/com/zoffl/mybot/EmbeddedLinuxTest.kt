package com.zoffl.mybot

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class EmbeddedLinuxTest {
    private fun runCommand(command: String): String {
        assumeTrue(InstrumentationRegistry.getArguments().getString("embeddedLinux") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val launch = Class.forName("com.zoffl.mybot.runtime.EmbeddedLinuxKt").getDeclaredMethod(
            "linuxProcess", Application::class.java, List::class.java, Map::class.java,
        )
        val child = launch.invoke(null, app, listOf("/bin/bash", "-c", command), emptyMap<String, String>()) as Process
        var stdout = ""
        var stderr = ""
        val out = thread { stdout = child.inputStream.bufferedReader().readText() }
        val err = thread { stderr = child.errorStream.bufferedReader().readText() }
        val finished = child.waitFor(240, TimeUnit.SECONDS)
        if (!finished) child.destroyForcibly()
        out.join(5000)
        err.join(5000)
        File(app.filesDir, "linux-probe.txt").writeText("uid=${android.os.Process.myUid()}\nfinished=$finished\n$stdout\n$stderr")
        assertTrue(stderr, finished)
        assertEquals(stderr, 0, child.exitValue())
        return stdout
    }

    @Test
    fun installPiDependencies() {
        val stdout = runCommand("""
            set -eu
            cd /opt/pi
            if [ ! -d node_modules-export ]; then mv node_modules node_modules-export; fi
            CI=1 pnpm install --ignore-scripts --config.node-linker=hoisted
            printf PI_DEPENDENCIES_OK
        """.trimIndent())
        assertTrue(stdout, stdout.endsWith("PI_DEPENDENCIES_OK"))
    }

    @Test
    fun linuxToolsRunInsideTheApp() {
        val stdout = runCommand("""
            set -eu
            node -e 'console.log(JSON.stringify({platform:process.platform,version:process.version}));console.log(require("node:child_process").execFileSync("/bin/sh",["-c","printf CHILD_PROCESS_OK"]).toString())'
            curl --fail --silent --show-error https://registry.npmjs.org/pnpm/latest -o /tmp/pnpm-metadata.json
            node -e 'console.log("HTTPS_OK",JSON.parse(require("node:fs").readFileSync("/tmp/pnpm-metadata.json")).name)'
            pnpm --version
            apt-get update -qq
            apt-get install -y --no-install-recommends jq
            printf '{"installed":true}' | jq -r '.installed'
        """.trimIndent())
        assertTrue(stdout, stdout.contains("CHILD_PROCESS_OK"))
        assertTrue(stdout, stdout.contains("HTTPS_OK pnpm"))
        assertTrue(stdout, stdout.trimEnd().endsWith("true"))
    }
}
