package com.zoffl.android.bot.device

import android.app.ActivityManager
import android.app.Application
import android.companion.CompanionDeviceManager
import android.companion.virtual.VirtualDeviceManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.hardware.HardwareBuffer
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.os.Bundle
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenPreviewProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.stateful.device.HiddenPreviewSession
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import java.nio.ByteBuffer
import java.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.AssociationInfoBuilder
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowProcess
import org.robolectric.shadows.ShadowSystemClock

fun mockHiddenDisplayNativeService() {
    mockNativeStatic("android.app.ActivityTaskManager", "getService") {
        (RuntimeEnvironment.getApplication() as HiddenDisplayNativeApplication).service
    }
}

fun releaseHiddenDisplayNativeService() {
    unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
}

fun releaseHiddenDisplayMocks() {
    unmockkConstructor(VirtualDisplay::class)
    unmockkConstructor(VirtualDeviceManager::class)
}

fun setupHiddenDisplayApp(app: HiddenDisplayNativeApplication, component: ComponentName) {
    ShadowProcess.setUid(2000)
    val intent = Intent(Intent.ACTION_MAIN).setComponent(component)
    shadowOf(app.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
        activityInfo = ActivityInfo().apply { packageName = component.packageName; name = component.className }
    })
    shadowOf(app.getSystemService(CompanionDeviceManager::class.java)).addAssociation(
        AssociationInfoBuilder.newBuilder().setId(9).setPackageName("com.android.shell")
            .setDeviceMacAddress("02:00:00:00:4d:42")
            .setDeviceProfile("android.app.role.COMPANION_DEVICE_APP_STREAMING").build(),
    )
}

fun hiddenDisplayLaunchSpec(component: ComponentName) =
    IntentLaunchSpec(action = Intent.ACTION_MAIN, component = component.flattenToString())

fun mockRgbaImage(width: Int, height: Int, red: Int, green: Int, blue: Int, rowPaddingBytes: Int = 0): Image {
    val rowStride = width * 4 + rowPaddingBytes
    val bytes = ByteArray(rowStride * height)
    for (y in 0 until height) {
        for (x in 0 until width) {
            val offset = y * rowStride + x * 4
            bytes[offset] = red.toByte()
            bytes[offset + 1] = green.toByte()
            bytes[offset + 2] = blue.toByte()
            bytes[offset + 3] = 255.toByte()
        }
    }
    val buffer = ByteBuffer.wrap(bytes)
    val plane = mockk<Image.Plane> {
        every { this@mockk.buffer } returns buffer
        every { this@mockk.rowStride } returns rowStride
        every { pixelStride } returns 4
    }
    val hwBuffer = mockk<HardwareBuffer>(relaxed = true) {
        every { usage } returns HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
    }
    return mockk {
        every { this@mockk.width } returns width
        every { this@mockk.height } returns height
        every { timestamp } returns System.nanoTime() + 1_000_000L
        every { hardwareBuffer } returns hwBuffer
        every { planes } returns arrayOf(plane)
        every { close() } just Runs
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
fun withHiddenDisplaySession(
    app: HiddenDisplayNativeApplication,
    component: ComponentName,
    provider: HiddenPreviewProviderGateway? = null,
    block: suspend TestScope.(HiddenDisplaySession, HiddenPreviewSession, (Long) -> Unit, MutableList<HiddenTakeoverEvent>) -> Unit,
) = runTest {
    val companions = shadowOf(app.getSystemService(CompanionDeviceManager::class.java))
    val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
    val events = mutableListOf<HiddenTakeoverEvent>()
    val shell = mockk<HiddenShell> {
        coEvery { run(*anyVararg()) } answers {
            val args = firstArg<Array<String>>()
            app.commands.add(args.toList())
            if (args[0] == "cmd") {
                if (app.authorizeAssociation) companions.addAssociation(
                    AssociationInfoBuilder.newBuilder().setId(10)
                        .setPackageName("com.android.shell").setDeviceMacAddress("02:00:00:00:4d:42")
                        .setDeviceProfile("android.app.role.COMPANION_DEVICE_APP_STREAMING").build(),
                )
                app.associationError?.let { return@answers Result.Failure(it) }
            }
            if (args[0] == "am") {
                app.launchException?.let { throw it }
                app.launchError?.let { return@answers Result.Failure(it) }
                app.launchIntents.add(Intent.parseUri(args[5], Intent.URI_INTENT_SCHEME))
                val unrelated = if (app.includeUnrelatedTasks) listOf(
                    ActivityManager.RunningTaskInfo().apply {
                        taskId = 39
                        javaClass.getField("displayId").setInt(this, 0)
                    },
                    ActivityManager.RunningTaskInfo().apply {
                        taskId = 40
                        javaClass.getField("displayId").setInt(this, args[4].toInt())
                    },
                    ActivityManager.RunningTaskInfo().apply {
                        taskId = 43
                        topActivity = ComponentName("com.example.other", "com.example.other.MainActivity")
                        javaClass.getField("displayId").setInt(this, args[4].toInt())
                    },
                ) else emptyList()
                app.currentTasks = unrelated + ActivityManager.RunningTaskInfo().apply {
                    taskId = 41
                    topActivity = component
                    javaClass.getField("displayId").setInt(this, args[4].toInt())
                }
            }
            Result.Success("")
        }
    }
    val tasks = HiddenTasks(app, dispatchers).also { it.initialize().assertSuccess() }
    val previewProvider = provider ?: mockk(relaxed = true) {
        coEvery { open(any()) } returns Result.Success(Unit)
        coEvery { sendBuffer(any()) } returns Result.Success(true)
        coEvery { close() } just Runs
    }
    val gateway = HiddenVirtualDisplayGateway(app, shell, previewProvider, dispatchers)
    val session = HiddenDisplaySession(tasks, gateway, shell, dispatchers)
    val preview = HiddenPreviewSession(gateway, dispatchers)
    val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        session.takeovers.collect { events += it }
    }
    try {
        block(session, preview, { ms ->
            ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
            advanceTimeBy(ms)
            runCurrent()
        }, events)
    } finally {
        job.cancel()
        preview.close()
        session.close()
    }
}

class HiddenDisplayNativeApplication : Application() {
    var currentTasks = emptyList<ActivityManager.RunningTaskInfo>()
    var queryFailure: RuntimeException? = null
    var removeDisplayOnQuery = false
    var includeUnrelatedTasks = false
    var launchError: DeviceError? = null
    var launchException: RuntimeException? = null
    var associationError: DeviceError? = null
    var authorizeAssociation = false
    val launchIntents = mutableListOf<Intent>()
    val commands = mutableListOf<List<String>>()
    val movedTaskIds = mutableListOf<Int>()
    val removedTaskIds = mutableListOf<Int>()
    val startedInTaskIntents = mutableListOf<Pair<Intent, Int>>()
    var moveTaskFailure: RuntimeException? = null
    var removeTaskFailure: RuntimeException? = null
    var startActivityResult: Int = 0
    val service: Any by lazy {
        val type = Class.forName("android.app.IActivityTaskManager")
        mockNativeService(type, setOf("getTasks", "moveTaskToFront", "removeTask", "startActivityAsUser")) { method, args ->
            when (method.name) {
                "getTasks" -> {
                    queryFailure?.let { throw it }
                    val hiddenDisplays = currentTasks.map { it.javaClass.getField("displayId").getInt(it) }
                        .filter { it != 0 }.distinct()
                    if (removeDisplayOnQuery && hiddenDisplays.isNotEmpty()) {
                        removeDisplayOnQuery = false
                        hiddenDisplays.forEach(ShadowDisplayManager::removeDisplay)
                    }
                    currentTasks
                }
                "moveTaskToFront" -> {
                    moveTaskFailure?.let { throw it }
                    val taskId = args[2] as Int
                    movedTaskIds.add(taskId)
                    val target = currentTasks.firstOrNull { it.taskId == taskId }
                    if (target != null) {
                        currentTasks = listOf(target) + currentTasks.filterNot { it.taskId == taskId }
                    }
                    Unit
                }
                "removeTask" -> {
                    removeTaskFailure?.let { throw it }
                    val taskId = args[0] as Int
                    removedTaskIds.add(taskId)
                    currentTasks = currentTasks.filterNot { it.taskId == taskId }
                    true
                }
                "startActivityAsUser" -> {
                    val intent = args[3] as Intent
                    val options = args[10] as? Bundle
                    val launchTaskId = options?.getInt("android.activity.launchTaskId", -1) ?: -1
                    startedInTaskIntents.add(intent to launchTaskId)
                    startActivityResult
                }
                else -> throw AssertionError("Unexpected task operation ${method.name}")
            }
        }
    }
}
