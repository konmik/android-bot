package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import com.zoffl.mybot.app.gateway.PROOT_PROJECTS_PATH
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class)
class PiHostProcessInvocationTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun buildsReleaseInvocationWithoutOptionalLoader32OrDebugCredential() {
        val nativeDir = temporary.newFolder("native-release")
        val runtimeRoot = temporary.newFolder("runtime-root")
        val tempDir = temporary.newFolder("tmp")
        val projectsDir = temporary.newFolder("projects")
        val homeDir = temporary.newFolder("home")

        val invocation = piHostInvocation(
            app = mockApp(nativeDir, debuggable = false, modelJson = null),
            runtimeRoot = runtimeRoot,
            temporaryDirectory = tempDir,
            projectsDirectory = projectsDir,
            homeDirectory = homeDir,
        )

        assertEquals("$nativeDir/libproot_exec.so", invocation.arguments.first())
        assertTrue(invocation.arguments.containsAll(listOf("--kill-on-exit", "--link2symlink", "-0", "-r", runtimeRoot.absolutePath)))
        assertTrue(invocation.arguments.containsAll(listOf("-w", PROOT_PROJECTS_PATH, "/usr/bin/env")))
        assertTrue(invocation.arguments.containsAll(listOf("/usr/local/bin/node", "/opt/mybot/pi-host.mjs")))
        assertEquals(
            setOf(
                "/dev",
                "/proc",
                "/sys",
                "${tempDir.absolutePath}:/tmp",
                "${projectsDir.absolutePath}:$PROOT_PROJECTS_PATH",
                "${homeDir.absolutePath}:/root",
            ),
            flagValues(invocation.arguments, "-b"),
        )
        assertEquals(nativeDir.absolutePath, invocation.environment["LD_LIBRARY_PATH"])
        assertEquals("$nativeDir/libproot_loader.so", invocation.environment["PROOT_LOADER"])
        assertEquals(tempDir.absolutePath, invocation.environment["PROOT_TMP_DIR"])
        assertFalse("PROOT_LOADER_32" in invocation.environment)
        assertFalse("DEEPSEEK_API_KEY" in invocation.environment)
        assertEquals(
            setOf("LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_TMP_DIR"),
            flagValues(invocation.arguments, "-u"),
        )
    }

    @Test
    fun buildsDebugInvocationWithLoader32AndDeepSeekCredential() {
        val nativeDir = temporary.newFolder("native-debug")
        File(nativeDir, "libproot_loader32.so").writeText("loader")
        val runtimeRoot = temporary.newFolder("runtime-root-debug")
        val tempDir = temporary.newFolder("tmp-debug")
        val projectsDir = temporary.newFolder("projects-debug")
        val homeDir = temporary.newFolder("home-debug")

        val invocation = piHostInvocation(
            app = mockApp(nativeDir, debuggable = true, modelJson = """{"apiKey":"test-secret"}"""),
            runtimeRoot = runtimeRoot,
            temporaryDirectory = tempDir,
            projectsDirectory = projectsDir,
            homeDirectory = homeDir,
        )

        assertEquals("$nativeDir/libproot_loader32.so", invocation.environment["PROOT_LOADER_32"])
        assertEquals("test-secret", invocation.environment["DEEPSEEK_API_KEY"])
        assertEquals(
            setOf("LD_LIBRARY_PATH", "PROOT_LOADER", "PROOT_LOADER_32", "PROOT_TMP_DIR"),
            flagValues(invocation.arguments, "-u"),
        )
    }

    private fun mockApp(nativeDir: File, debuggable: Boolean, modelJson: String?): Application {
        val info = ApplicationInfo().apply {
            nativeLibraryDir = nativeDir.absolutePath
            flags = if (debuggable) ApplicationInfo.FLAG_DEBUGGABLE else 0
        }
        val assets = mockk<AssetManager> {
            every { open("runtime/model.json") } answers {
                ByteArrayInputStream(checkNotNull(modelJson).toByteArray())
            }
        }
        return mockk {
            every { applicationInfo } returns info
            every { getAssets() } returns assets
        }
    }

    private fun flagValues(arguments: List<String>, flag: String): Set<String> =
        arguments.zipWithNext().filter { (key, _) -> key == flag }.map { (_, value) -> value }.toSet()
}
