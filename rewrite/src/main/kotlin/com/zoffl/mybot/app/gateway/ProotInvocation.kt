package com.zoffl.mybot.app.gateway

import android.app.Application
import android.content.pm.ApplicationInfo
import com.zoffl.mybot.app.util.appJson
import java.io.File
import kotlinx.serialization.Serializable

const val PROJECTS_RELATIVE_PATH = "linux/data/projects"
const val LINUX_HOME_RELATIVE_PATH = "linux/data/home"
const val PROOT_PROJECTS_PATH = "/projects"

data class ProotInvocation(val arguments: List<String>, val environment: Map<String, String>)

@Serializable
private data class DebugDeepSeekCredential(val apiKey: String)

fun piHostInvocation(
    app: Application,
    runtimeRoot: File,
    temporaryDirectory: File,
    projectsDirectory: File,
    homeDirectory: File,
): ProotInvocation {
    val native = app.applicationInfo.nativeLibraryDir
    val environment = mutableMapOf(
        "LD_LIBRARY_PATH" to native,
        "PROOT_LOADER" to "$native/libproot_loader.so",
        "PROOT_TMP_DIR" to temporaryDirectory.absolutePath,
        "HOME" to "/root",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "TMPDIR" to "/tmp",
        "SHELL" to "/bin/bash",
        "LANG" to "C.UTF-8",
    )
    if (File(native, "libproot_loader32.so").isFile) {
        environment["PROOT_LOADER_32"] = "$native/libproot_loader32.so"
    }
    if ((app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
        val credential = app.assets.open("runtime/model.json").bufferedReader().use {
            appJson.decodeFromString<DebugDeepSeekCredential>(it.readText())
        }
        environment["DEEPSEEK_API_KEY"] = credential.apiKey
    }
    val arguments = buildList {
        addAll(listOf("$native/libproot_exec.so", "--kill-on-exit", "--link2symlink", "-0", "-r", runtimeRoot.absolutePath))
        val mounts = listOf(
            "/dev",
            "/proc",
            "/sys",
            "${temporaryDirectory.absolutePath}:/tmp",
            "${projectsDirectory.absolutePath}:$PROOT_PROJECTS_PATH",
            "${homeDirectory.absolutePath}:/root",
        )
        for (mount in mounts) {
            addAll(listOf("-b", mount))
        }
        addAll(listOf("-w", PROOT_PROJECTS_PATH, "/usr/bin/env"))
        for (key in environment.keys.filter { it.startsWith("PROOT_") || it == "LD_LIBRARY_PATH" }) {
            addAll(listOf("-u", key))
        }
        addAll(listOf("/usr/local/bin/node", "/opt/mybot/pi-host.mjs"))
    }
    return ProotInvocation(arguments, environment)
}
