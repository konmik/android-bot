package com.zoffl.mybot

import android.app.Application
import android.app.NotificationManager
import android.app.UiAutomation
import android.content.Intent
import android.os.Bundle
import android.graphics.BitmapFactory
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.ImeAction
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.ChatScreen
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class DeviceControlTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as Application
    private lateinit var automation: UiAutomation
    private lateinit var owner: String
    private var previousServices = ""
    private var previousEnabled = ""
    private val owners = mutableListOf<String>()
    private val executor = Executors.newCachedThreadPool()
    private val root by lazy {
        val type = Class.forName("com.zoffl.mybot.runtime.AgentEnvironment")
        val environment = type.getDeclaredConstructor(Application::class.java).newInstance(app)
        type.getDeclaredMethod("install").apply { isAccessible = true }.invoke(environment) as File
    }

    @Before
    fun setUp() {
        automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        previousServices = shell("settings get secure enabled_accessibility_services").trim()
        previousEnabled = shell("settings get secure accessibility_enabled").trim()
        DeviceControl.start(app)
        owner = register()
        val component = "${app.packageName}/com.zoffl.mybot.device.DeviceAccessibilityService"
        val services = previousServices.takeUnless { it == "null" }.orEmpty()
            .split(':').filter { it.isNotBlank() }.plus(component).distinct().joinToString(":")
        shell("settings put secure enabled_accessibility_services $services")
        shell("settings put secure accessibility_enabled 1")
        compose.waitUntil(15_000) { DeviceControl.connected.value }
    }

    @After
    fun tearDown() {
        owners.forEach(DeviceControl::unregister)
        executor.shutdownNow()
        if (::automation.isInitialized) {
            restoreSetting("enabled_accessibility_services", previousServices)
            restoreSetting("accessibility_enabled", previousEnabled)
        }
    }

    @Test
    fun screenObservationKeepsTheGrantedAppResponsive() {
        val main = Looper.getMainLooper()
        val handler = Handler(main)
        val callbacks = HandlerThread("slow-accessibility-callbacks").apply { start() }
        val blocked = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        val receiver = object : ResultReceiver(Handler(callbacks.looper)) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                when (resultCode) {
                    SlowAccessibilityActivity.BLOCKED -> blocked.countDown()
                    SlowAccessibilityActivity.UNBLOCKED -> unblocked.countDown()
                }
            }
        }
        val fixture = Intent().setClassName(instrumentation.context.packageName, SlowAccessibilityActivity::class.java.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(SlowAccessibilityActivity.RECEIVER, receiver)
        instrumentation.context.startActivity(fixture)
        var capturedStack = ""
        var heartbeats = 0
        var observedWhileBlocked = false
        var observation: java.util.concurrent.Future<JSONObject>? = null
        try {
            assertTrue("The external activity did not start its blocked UI interval", blocked.await(10, TimeUnit.SECONDS))
            val pending = executor.submit<JSONObject> { request(owner, "screen", timeoutMs = 30_000) }
            observation = pending
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (!pending.isDone && SystemClock.uptimeMillis() < deadline) {
                val heartbeat = CountDownLatch(1)
                handler.post { heartbeat.countDown() }
                val heartbeatDeadline = SystemClock.uptimeMillis() + 1_000
                while (heartbeat.count > 0 && SystemClock.uptimeMillis() < heartbeatDeadline) {
                    val stack = main.thread.stackTrace
                    if (capturedStack.isEmpty() && stack.any { it.className.contains("DeviceAccessibilityService") }) {
                        capturedStack = stack.joinToString("\n")
                        Log.i("DeviceControlTest", "Main thread during screen observation\n$capturedStack")
                    }
                    heartbeat.await(10, TimeUnit.MILLISECONDS)
                }
                assertTrue("Main thread did not process input during screen observation\n$capturedStack", heartbeat.count == 0L)
                heartbeats++
                if (unblocked.count > 0L && !pending.isDone && DeviceControl.active.value) observedWhileBlocked = true
                Thread.sleep(25)
            }
            assertTrue("No main-thread heartbeat ran during screen observation", heartbeats > 0)
            assertTrue("The screen request did not run while the external UI was blocked", observedWhileBlocked)
            val response = pending.get(5, TimeUnit.SECONDS)
            assertTrue(response.toString(), response.getBoolean("ok"))
            val screen = response.getJSONObject("result")
            assertEquals(screen.toString(), instrumentation.context.packageName, screen.getString("app"))
            assertTrue(screen.toString(), elements(screen).any { it.optString("text") == SlowAccessibilityActivity.LABEL })
        } finally {
            observation?.cancel(true)
            instrumentation.context.startActivity(Intent(fixture).putExtra(SlowAccessibilityActivity.FINISH, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            callbacks.quitSafely()
        }
    }

    @Test
    fun bundledCliControlsMenusTextAndCoordinatesAndRejectsStaleReferences() {
        fixture()
        success("wait", "idle", "--quiet-ms", "200")
        val screen = success("screen")
        assertFalse(screen.toString(), elements(screen).any { it.has("bounds") })
        assertTrue(screen.toString(), elements(screen).any { it.optString("text") == "More" })
        val oldReference = elements(screen).first { it.optString("text") == "More" }.getString("ref")
        success("click", "--text", "More")
        compose.onNodeWithText("Submenu").assertIsDisplayed()
        assertError("stale_reference", cli("click", "--ref", oldReference))
        success("wait", "--text", "Submenu")
        success("click", "--text", "Submenu")
        success("wait", "--text", "Choose item")
        success("click", "--text", "Choose item")
        success("wait", "--text", "Chosen")
        success("type", "Typed by phone", "--description", "Entry")
        compose.onNodeWithText("Typed by phone").assertIsDisplayed()
        assertError("ambiguous", cli("click", "--text", "Repeated"))
        success("tap", "--text", "Coordinate target")
        success("wait", "--text", "Tapped")
        compose.onNodeWithText("Tapped").assertIsDisplayed()
        success("wait", "idle", "--quiet-ms", "200")
        val beforeChange = success("screen")
        success("type", "Changed text", "--description", "Entry")
        success("wait", "idle", "--quiet-ms", "200")
        val delta = success("screen", "--since", beforeChange.getString("snapshot"))
        assertEquals(beforeChange.getString("snapshot"), delta.getString("since"))
        assertTrue(delta.toString(), delta.getJSONArray("changed").length() + delta.getJSONArray("added").length() > 0)
        val reconstructed = elements(beforeChange).associate { it.getString("ref") to it.toString() }.toMutableMap()
        val removed = delta.getJSONArray("removed")
        for (index in 0 until removed.length()) reconstructed.remove(removed.getString(index))
        (delta.getJSONArray("added").objects() + delta.getJSONArray("changed").objects()).forEach {
            reconstructed[it.getString("ref")] = it.toString()
        }
        assertEquals(elements(success("screen")).associate { it.getString("ref") to it.toString() }, reconstructed)
    }

    @Test
    fun observationsHidePasswordsAndAmbiguousMatchesCanBeSelectedByReference() {
        fixture()
        success("wait", "idle", "--quiet-ms", "200")
        val screen = success("screen")
        assertFalse(screen.toString(), screen.toString().contains("hidden-password"))
        assertTrue(screen.toString(), elements(screen).any { it.optJSONArray("state")?.toString()?.contains("password") == true })
        val response = cli("click", "--text", "Repeated")
        assertError("ambiguous", response)
        val matches = response.getJSONObject("error").getJSONObject("details").getJSONArray("matches")
        assertEquals(2, matches.length())
        success("click", "--ref", matches.getJSONObject(0).getString("ref"))
    }

    @Test
    fun bundledCliDispatchesIntentsAndNavigatesAnotherApp() {
        fixture()
        success("intent", "--action", "android.settings.SETTINGS")
        success("wait", "idle", "--quiet-ms", "400")
        val screen = success("screen")
        assertEquals(screen.toString(), "com.android.settings", screen.getString("app"))
        success("press", "back")
        success("wait", "--text", "More")
        compose.onNodeWithText("More").assertIsDisplayed()
    }

    @Test
    fun foregroundNotificationStopCancelsDeviceControl() {
        fixture()
        shell("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
        val service = Intent(app, SessionService::class.java)
        app.startForegroundService(service)
        try {
            val manager = app.getSystemService(NotificationManager::class.java)
            compose.waitUntil(10_000) { manager.activeNotifications.any { it.id == 1 } }
            val waiting = executor.submit<JSONObject> {
                request(owner, "wait", JSONObject().put("text", "Never appears"), 30_000)
            }
            compose.waitUntil(5_000) {
                manager.activeNotifications.any { it.id == 1 && it.notification.actions?.any { action -> action.title == "Stop" } == true }
            }
            manager.activeNotifications.first { it.id == 1 }.notification.actions.first { it.title == "Stop" }.actionIntent.send()
            assertError("cancelled", waiting.get(5, TimeUnit.SECONDS))
            assertError("stopped", request(owner, "screen"))
        } finally { app.stopService(service) }
    }

    @Test
    fun bundledCliPerformsLongClicksLongPressesSwipesAndEditorActions() {
        fixture()
        success("long-click", "--text", "Hold target")
        success("wait", "--text", "Held 1")
        success("long-press", "--text", "Hold target")
        success("wait", "--text", "Held 2")
        success("click", "--description", "Entry")
        success("type", "Submit this", "--description", "Entry")
        success("editor-action", "--description", "Entry")
        success("wait", "--text", "Submitted")
        success("press", "back")
        success("wait", "idle", "--quiet-ms", "200")
        val screen = success("screen", "--bounds")
        val rows = elements(screen).first { it.optString("description") == "Rows" }.getJSONArray("bounds")
        val x = (rows.getInt(0) + rows.getInt(2)) / 2
        val height = rows.getInt(3) - rows.getInt(1)
        val start = rows.getInt(3) - height / 5
        val end = rows.getInt(1) + height / 5
        success("swipe", "$x", "$start", "$x", "$end")
        success("wait", "idle", "--quiet-ms", "200")
        val after = success("screen")
        assertFalse(after.toString(), elements(after).any { it.optString("text") == "Row 0" })
    }

    @Test
    fun bundledCliScrollsToBottomAndCapturesScreenshot() {
        fixture()
        success("wait", "idle", "--quiet-ms", "200")
        val targeted = success("scroll", "--description", "Rows", "--until-text", "Row 20")
        assertEquals(targeted.toString(), "target", targeted.getString("reason"))
        assertTrue(targeted.toString(), targeted.getInt("scrolls") > 1)
        val scrolled = success("scroll", "bottom", "--description", "Rows", "--max-scrolls", "50")
        assertTrue(scrolled.toString(), scrolled.getInt("scrolls") > 0)
        assertTrue(scrolled.toString(), elements(scrolled.getJSONObject("screen")).any { it.optString("text") == "Final row" })
        success("wait", "--text", "Final row")
        compose.onNodeWithText("Final row").assertIsDisplayed()
        val screenshot = success("screenshot")
        val path = screenshot.getString("path")
        assertTrue(path.startsWith("/device-control/screenshots/"))
        val file = File(app.filesDir, path.removePrefix("/"))
        assertTrue(file.absolutePath, file.length() > 0)
        assertTrue(screenshot.getInt("width") > 0)
        assertTrue(screenshot.getInt("height") > 0)
        assertTrue(screenshot.getInt("width") <= 2000)
        assertTrue(screenshot.getInt("height") <= 2000)
        assertTrue(file.length() <= 3 * 1024 * 1024)
        val image = BitmapFactory.decodeFile(file.absolutePath)
        try {
            assertEquals(image.width, screenshot.getInt("width"))
            assertEquals(image.height, screenshot.getInt("height"))
            assertEquals(screenshot.getInt("screenWidth").toDouble(), image.width * screenshot.getDouble("scaleX"), 0.001)
            assertEquals(screenshot.getInt("screenHeight").toDouble(), image.height * screenshot.getDouble("scaleY"), 0.001)
        } finally { image.recycle() }
        assertEquals(listOf(137, 80, 78, 71, 13, 10, 26, 10), file.inputStream().use { input ->
            ByteArray(8).also { assertEquals(8, input.read(it)) }.map { it.toInt() and 255 }
        })
        val read = runtime("/usr/local/bin/node", "--import", "/opt/pi/packages/coding-agent/src/experimental/source-resolver.ts",
            "--input-type=module", "--eval", """
                import { BACKGROUND_CONTEXT } from '/opt/pi/packages/chord/src/context/index.ts';
                import { NodeExecutionEnv } from '/opt/pi/packages/durable/src/env/node.ts';
                import { createReadTool } from '/opt/pi/packages/durable/src/tools/read.ts';
                const api = { env: new NodeExecutionEnv({ cwd: '/' }), agent: async () => ({}) };
                const result = await createReadTool().execute({ path: process.argv[1] }, api, BACKGROUND_CONTEXT);
                console.log(JSON.stringify({ ok: !result.isError,
                    result: { images: result.output.filter(block => block.type === 'image').length },
                    diagnostics: result.diagnostics }));
                if (result.isError) process.exitCode = 1;
            """.trimIndent(), path)
        assertTrue(read.toString(), read.getBoolean("ok"))
        assertEquals(read.toString(), 1, read.getJSONObject("result").getInt("images"))
    }

    @Test
    fun waitsTimeoutAndStopCancelsTheOwnerWhileOtherConversationsCanResume() {
        fixture()
        val client = LocalSocket()
        client.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        val pending = JSONObject().put("id", "disconnect-test").put("owner", owner).put("command", "wait")
            .put("args", JSONObject().put("text", "Never appears")).put("timeoutMs", 30_000)
        client.outputStream.write((pending.toString() + "\n").toByteArray())
        client.outputStream.flush()
        compose.waitUntil(5_000) { DeviceControl.active.value }
        client.close()
        compose.waitUntil(5_000) { request(owner, "screen").getBoolean("ok") }
        DeviceControl.finish(owner)
        assertError("timeout", request(owner, "wait", JSONObject().put("text", "Never appears"), 250))
        DeviceControl.finish(owner)
        compose.waitUntil(5_000) { !DeviceControl.active.value }
        val waiting = executor.submit<JSONObject> {
            request(owner, "wait", JSONObject().put("text", "Never appears"), 30_000)
        }
        compose.waitUntil(5_000) { DeviceControl.active.value }
        val other = register()
        assertError("busy", request(other, "screen"))
        DeviceControl.stop()
        assertError("cancelled", waiting.get(5, TimeUnit.SECONDS))
        assertError("stopped", request(owner, "screen"))
        assertTrue(request(owner, "status").getJSONObject("result").getBoolean("stopped"))
        assertTrue(request(other, "screen").getBoolean("ok"))
        DeviceControl.finish(other)
        DeviceControl.resume(owner)
        assertTrue(request(owner, "screen").getBoolean("ok"))
        DeviceControl.unregister(owner)
        assertError("invalid_owner", request(owner, "status"))
    }

    @Test
    fun missingAccessSnackbarAppearsOnlyAfterARealControlFailure() {
        var settingsOpened = 0
        val displayedOwner = mutableStateOf(owner)
        compose.setContent {
            val required by DeviceControl.accessRequiredOwners.collectAsState()
            ChatScreen(
                ChatState(phase = ChatPhase.Ready, requiresDeviceControlAccess = displayedOwner.value in required),
                {}, onDeviceControlSettings = { settingsOpened++ },
            )
        }
        val warning = compose.onNodeWithText("Device control needs accessibility access.")
        warning.assertDoesNotExist()
        assertError("not_found", cli("click", "--text", "No such control"))
        warning.assertDoesNotExist()
        DeviceControl.finish(owner)
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure accessibility_enabled 0")
        compose.waitUntil(10_000) { !DeviceControl.connected.value }
        warning.assertDoesNotExist()
        assertFalse(success("status").getBoolean("connected"))
        warning.assertDoesNotExist()
        assertError("disconnected", cli("screen"))
        warning.assertIsDisplayed()
        val settings = compose.onNodeWithText("Accessibility settings")
        val editorBounds = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue(settings.fetchSemanticsNode().boundsInRoot.bottom <= editorBounds.top)
        assertTrue(warning.fetchSemanticsNode().boundsInRoot.bottom <= editorBounds.top)
        compose.mainClock.advanceTimeBy(15_000)
        warning.assertIsDisplayed()
        settings.performClick()
        compose.runOnIdle { assertEquals(1, settingsOpened) }
        DeviceControl.finish(owner)
        DeviceControl.resume(owner)
        warning.assertIsDisplayed()
        val other = register()
        compose.runOnIdle { displayedOwner.value = other }
        warning.assertDoesNotExist()
        compose.runOnIdle { displayedOwner.value = owner }
        warning.assertIsDisplayed()
        val component = "${app.packageName}/com.zoffl.mybot.device.DeviceAccessibilityService"
        shell("settings put secure enabled_accessibility_services $component")
        shell("settings put secure accessibility_enabled 1")
        compose.waitUntil(10_000) { DeviceControl.connected.value }
        warning.assertDoesNotExist()
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure accessibility_enabled 0")
        compose.waitUntil(10_000) { !DeviceControl.connected.value }
        warning.assertDoesNotExist()
        assertError("disconnected", cli("screen"))
        warning.assertIsDisplayed()
        DeviceControl.unregister(owner)
        warning.assertDoesNotExist()
    }

    @Test
    fun disablingAccessibilityMakesTheRealCliReportDisconnected() {
        fixture()
        success("screen")
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure accessibility_enabled 0")
        compose.waitUntil(10_000) { !DeviceControl.connected.value }
        assertFalse(success("status").getBoolean("connected"))
        assertError("disconnected", cli("screen"))
    }

    private fun fixture() {
        compose.setContent {
            MaterialTheme {
                var menu by remember { mutableStateOf(false) }
                var submenu by remember { mutableStateOf(false) }
                var chosen by remember { mutableStateOf(false) }
                var tapped by remember { mutableStateOf(false) }
                var held by remember { mutableStateOf(0) }
                var submitted by remember { mutableStateOf(false) }
                var value by remember { mutableStateOf("") }
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Button(onClick = { menu = true }) { Text("More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Submenu") }, onClick = { menu = false; submenu = true })
                    }
                    DropdownMenu(expanded = submenu, onDismissRequest = { submenu = false }) {
                        DropdownMenuItem(text = { Text("Choose item") }, onClick = { submenu = false; chosen = true })
                    }
                    if (chosen) Text("Chosen")
                    OutlinedTextField(value, { value = it }, modifier = Modifier.semantics { contentDescription = "Entry" },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitted = true }))
                    OutlinedTextField("hidden-password", {}, visualTransformation = PasswordVisualTransformation())
                    if (submitted) Text("Submitted")
                    Text("Hold target", Modifier.combinedClickable(onClick = {}, onLongClick = { held++ }))
                    if (held > 0) Text("Held $held")
                    Button(onClick = { tapped = true }) { Text("Coordinate target") }
                    if (tapped) Text("Tapped")
                    Button(onClick = {}) { Text("Repeated") }
                    Button(onClick = {}) { Text("Repeated") }
                    LazyColumn(Modifier.weight(1f).semantics { contentDescription = "Rows" }) {
                        items(40) { index -> Text(if (index == 39) "Final row" else "Row $index", Modifier.height(70.dp)) }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun register(): String = DeviceControl.register().also(owners::add)

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun restoreSetting(key: String, value: String) {
        shell(if (value == "null" || value.isEmpty()) "settings delete secure $key" else "settings put secure $key $value")
    }

    private fun elements(result: JSONObject): List<JSONObject> = result.getJSONArray("elements").objects()

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)

    private fun success(vararg args: String): JSONObject {
        val response = cli(*args)
        assertTrue(response.toString(), response.getBoolean("ok"))
        return response.getJSONObject("result")
    }

    private fun assertError(code: String, response: JSONObject) {
        assertFalse(response.toString(), response.getBoolean("ok"))
        assertEquals(response.toString(), code, response.getJSONObject("error").getString("code"))
    }

    private fun cli(vararg args: String): JSONObject = runtime("/usr/local/bin/phone", *args)

    private fun runtime(vararg args: String): JSONObject {
        val native = app.applicationInfo.nativeLibraryDir
        val command = listOf("$native/libproot_exec.so", "--link2symlink", "-0", "-r", root.absolutePath) +
            listOf("/dev", "/proc", "/sys", "${app.filesDir}/device-control:/device-control").flatMap { listOf("-b", it) } +
            listOf("-w", "/", "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/bin:/usr/bin:/bin",
                "PHONE_OWNER=$owner", "PHONE_SOCKET=/device-control/control.sock") + args
        val builder = ProcessBuilder(command).directory(app.filesDir)
        builder.environment().clear()
        builder.environment().putAll(mapOf("LD_LIBRARY_PATH" to native, "PROOT_LOADER" to "$native/libproot_loader.so",
            "PROOT_LOADER_32" to "$native/libproot_loader32.so", "PROOT_TMP_DIR" to app.cacheDir.absolutePath))
        val child = builder.start()
        val stdout = executor.submit<String> { child.inputStream.bufferedReader().use { it.readText() } }
        val stderr = executor.submit<String> { child.errorStream.bufferedReader().use { it.readText() } }
        try {
            compose.waitUntil(90_000) { !child.isAlive }
            val output = stdout.get(5, TimeUnit.SECONDS).trim()
            val errors = stderr.get(5, TimeUnit.SECONDS).trim()
            assertTrue("phone output=$output stderr=$errors", output.startsWith("{"))
            val response = JSONObject(output)
            assertEquals(response.toString(), if (response.getBoolean("ok")) 0 else 1, child.exitValue())
            return response
        } finally {
            child.destroy()
        }
    }

    private fun request(owner: String, command: String, args: JSONObject = JSONObject(), timeoutMs: Long = 10_000): JSONObject {
        return LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = (timeoutMs + 5_000).toInt()
            val request = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
                .put("command", command).put("args", args).put("timeoutMs", timeoutMs)
            socket.outputStream.write((request.toString() + "\n").toByteArray())
            socket.outputStream.flush()
            JSONObject(socket.inputStream.bufferedReader().readLine())
        }
    }
}
