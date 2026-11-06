package com.zoffl.mybot

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import com.zoffl.mybot.stateful.readiness.Readiness

import kotlin.IgnorableReturnValue

import com.zoffl.mybot.util.assertSuccess

import android.app.Application
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationManager
import android.app.UiAutomation
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.os.Bundle
import android.os.IBinder
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.ImeAction
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.TestApp as App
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
import androidx.test.filters.LargeTest
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.ui.test.hasContentDescription
import org.koin.mp.KoinPlatform
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.stopAgentProcess

@LargeTest
class DeviceControlTest {
    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    @get:Rule(order = 0)
    val screenCredential = DisposableScreenCredentialRule()

    @get:Rule(order = 2)
    val compose = createComposeRule()

    @get:Rule(order = 3)
    val handwriting = withoutStylusHandwriting()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as Application
    private lateinit var automation: UiAutomation
    private lateinit var owner: String
    private var previousServices = ""
    private var previousEnabled = ""
    private val owners = mutableListOf<String>()
    private val executor = Executors.newCachedThreadPool()
    @Before
    fun setUp() {
        automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        previousServices = shell("settings get secure enabled_accessibility_services").trim()
        previousEnabled = shell("settings get secure accessibility_enabled").trim()
        testDeviceControl().start(helperCoverage.context).assertSuccess()
        owner = register()
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure accessibility_enabled 0")
        connect().assertSuccess()
        compose.waitUntil(15_000) { testDeviceControl().state.value is Readiness.Ready }
    }

    @After
    fun tearDown() {
        owners.forEach(testDeviceControl()::unregister)
        executor.shutdownNow()
        runBlocking { helperCoverage.disconnect().assertSuccess() }
        if (::automation.isInitialized) {
            restoreSetting("enabled_accessibility_services", previousServices)
            restoreSetting("accessibility_enabled", previousEnabled)
        }
    }

    @Test
    fun screenshotsAndScaledCoordinatesControlMenusAndFocusedInput() {
        fixture()
        success("wait", "idle", "--quiet-ms", "200")
        tap("More")
        compose.onNodeWithText("Submenu").assertIsDisplayed()
        tap("Submenu")
        tap("Choose item")
        compose.onNodeWithText("Chosen").assertIsDisplayed()
        var input: AccessibilityNodeInfo? = null
        compose.waitUntil(5000) {
            input = automation.windows.asSequence().mapNotNull { findDescription(it.root, "Entry") }.firstOrNull()
            input != null
        }
        val inputBounds = Rect().also(input!!::getBoundsInScreen)
        tapPoint(inputBounds.exactCenterX(), inputBounds.exactCenterY())
        success("type", "Typed by phone")
        compose.onNodeWithText("Typed by phone").assertIsDisplayed()
        success("editor-action")
        compose.onNodeWithText("Submitted").assertIsDisplayed()
        tap("Typed by phone")
        compose.waitUntil(5_000) { automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        success("wait", "idle", "--quiet-ms", "300")
        success("press", "back")
        success("wait", "idle", "--quiet-ms", "300")
        tap("Hold target", long = true)
        compose.onNodeWithText("Held 1").assertIsDisplayed()
        tap("Coordinate target")
        compose.onNodeWithText("Tapped").assertIsDisplayed()
        val rows = compose.onNode(hasContentDescription("Rows")).fetchSemanticsNode().boundsInWindow
        val frame = success("screenshot")
        success("swipe", (rows.center.x / frame.getDouble("scaleX")).toInt().toString(),
            ((rows.bottom - rows.height / 5) / frame.getDouble("scaleY")).toInt().toString(),
            (rows.center.x / frame.getDouble("scaleX")).toInt().toString(),
            ((rows.top + rows.height / 5) / frame.getDouble("scaleY")).toInt().toString(),
            "--screenshot-id", frame.getString("screenshotId"))
        success("wait", "idle", "--quiet-ms", "200")
        compose.onNodeWithText("Row 0").assertDoesNotExist()
    }

    @Test
    fun screenshotsArePngAndCoordinatesRequireACaptureAndQueriesAreDisabled() {
        fixture()
        assertError("screenshot_required", request(owner, "tap", JSONObject().put("x", 20).put("y", 20)))
        val screenshot = success("screenshot")
        val path = screenshot.getString("path")
        val file = File(app.filesDir, path.removePrefix("/"))
        val image = BitmapFactory.decodeFile(file.absolutePath)
        try {
            assertEquals(image.width, screenshot.getInt("width"))
            assertEquals(image.height, screenshot.getInt("height"))
            assertTrue(minOf(image.width, image.height) <= 720)
            assertTrue(image.width <= screenshot.getInt("screenWidth"))
            assertTrue(image.height <= screenshot.getInt("screenHeight"))
            assertEquals(screenshot.getInt("screenWidth").toDouble(), image.width * screenshot.getDouble("scaleX"), 0.001)
            assertEquals(screenshot.getInt("screenHeight").toDouble(), image.height * screenshot.getDouble("scaleY"), 0.001)
        } finally { image.recycle() }
        assertEquals(listOf(137, 80, 78, 71, 13, 10, 26, 10), file.inputStream().use { input ->
            ByteArray(8).also { assertEquals(8, input.read(it)) }.map { it.toInt() and 255 }
        })
        for (command in listOf("screen", "find", "click", "long-click", "scroll")) {
            assertError("invalid_request", request(owner, command))
        }
        assertError("disabled", request(owner, "type", JSONObject().put("value", "x").put("text", "Entry")))
        assertError("invalid_arguments", request(owner, "tap", JSONObject().put("screenshotId", screenshot.getString("screenshotId"))
            .put("x", screenshot.getInt("width")).put("y", 0)))
    }

    @Test
    fun snapshotOwnershipAndReleaseRejectStaleCoordinates() {
        fixture()
        val frame = success("screenshot")
        val args = JSONObject().put("screenshotId", frame.getString("screenshotId")).put("x", 20).put("y", 20)
        val other = register()
        assertError("busy", request(other, "tap", args))
        success("release")
        assertError("stale_screenshot", request(other, "tap", args))
        testDeviceControl().finish(other)
        assertError("stale_screenshot", request(owner, "tap", args))
        testDeviceControl().finish(owner)
        testDeviceControl().resume(owner)
        assertError("stale_screenshot", request(owner, "tap", args))
    }

    @Test
    fun atomicBatchStopsOnFailureAndHoldsControlUntilCompletion() {
        fixture()
        val batch = JSONObject().put("actions", JSONArray()
            .put(JSONObject().put("command", "wait").put("args", JSONObject().put("idle", true).put("quietMs", 1200)))
            .put(JSONObject().put("command", "screenshot")))
        val pending = executor.submit<JSONObject> { request(owner, "batch", batch) }
        compose.waitUntil(5000) { when (val control = testDeviceControl().state.value) { is Readiness.Ready -> control.state.active; is Readiness.Partial -> control.state.active; Readiness.Loading, Readiness.NotSetUp -> false } }
        assertError("busy", request(owner, "screenshot"))
        assertTrue(pending.get(5000, TimeUnit.MILLISECONDS).getBoolean("ok"))
        success("release")
        val failed = JSONObject().put("actions", JSONArray()
            .put(JSONObject().put("command", "tap").put("args", JSONObject().put("x", 1).put("y", 1)))
            .put(JSONObject().put("command", "intent").put("args", JSONObject().put("action", "android.settings.SETTINGS"))))
        assertError("screenshot_required", request(owner, "batch", failed))
        compose.onNodeWithText("More").assertIsDisplayed()
    }

    @Test
    fun screenshotsKeepTheMainThreadResponsiveWhileAnExternalUiIsBlocked() {
        val callbacks = HandlerThread("screenshot-test-callbacks").apply { start() }
        val ready = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        var controller: ResultReceiver? = null
        val receiver = object : ResultReceiver(Handler(callbacks.looper)) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                when (resultCode) {
                    SlowAccessibilityActivity.READY -> {
                        controller = resultData!!.getParcelable(SlowAccessibilityActivity.CONTROLLER, ResultReceiver::class.java)
                        ready.countDown()
                    }
                    SlowAccessibilityActivity.BLOCKED -> blocked.countDown()
                    SlowAccessibilityActivity.UNBLOCKED -> unblocked.countDown()
                }
            }
        }
        val fixture = Intent().setClassName(instrumentation.context.packageName, SlowAccessibilityActivity::class.java.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(SlowAccessibilityActivity.RECEIVER, receiver)
        try {
            instrumentation.context.startActivity(fixture)
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            compose.waitUntil(5000) { findText(automation.rootInActiveWindow, SlowAccessibilityActivity.LABEL) != null }
            checkNotNull(controller).send(SlowAccessibilityActivity.BLOCK, Bundle.EMPTY)
            assertTrue(blocked.await(10, TimeUnit.SECONDS))
            val sent = CountDownLatch(1)
            val pending = executor.submit<JSONObject> { request(owner, "screenshot", onSent = sent::countDown) }
            assertTrue(sent.await(5, TimeUnit.SECONDS))
            val heartbeat = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
            assertTrue(heartbeat.await(1, TimeUnit.SECONDS))
            assertEquals(1L, unblocked.count)
            checkNotNull(controller).send(SlowAccessibilityActivity.RELEASE, Bundle.EMPTY)
            assertTrue(unblocked.await(5, TimeUnit.SECONDS))
            val response = pending.get(10, TimeUnit.SECONDS)
            assertTrue(response.toString(), response.getBoolean("ok"))
        } finally {
            controller?.send(SlowAccessibilityActivity.RELEASE, Bundle.EMPTY)
            instrumentation.context.startActivity(Intent().setClassName(instrumentation.context.packageName, SlowAccessibilityActivity::class.java.name)
                .putExtra(SlowAccessibilityActivity.FINISH, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            callbacks.quitSafely()
        }
    }

    @Test
    fun foregroundNotificationStopCancelsDeviceControl() {
        fixture()
        shell("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
        val service = Intent(app, SessionService::class.java)
        val connected = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { connected.countDown() }
            override fun onServiceDisconnected(name: ComponentName) {}
        }
        app.startService(service)
        val bound = app.bindService(service, connection, Context.BIND_AUTO_CREATE)
        try {
            assertTrue(bound)
            assertTrue(connected.await(5, TimeUnit.SECONDS))
            compose.waitForIdle()
            val manager = app.getSystemService(NotificationManager::class.java)
            val providers = KoinPlatform.getKoin().get<ProviderModelsClient>()
            compose.waitUntil(15_000) {
                when (val provider = providers.state.value) {
                    is Readiness.Ready -> !provider.state.working
                    is Readiness.Partial -> !provider.state.working
                    Readiness.Loading -> false
                    Readiness.NotSetUp -> true
                } && manager.activeNotifications.none { it.id == 1 && it.notification.actions?.any { action -> action.title == "Stop" } == true }
            }
            val waiting = executor.submit<JSONObject> {
                request(owner, "batch", JSONObject().put("actions", JSONArray()
                    .put(JSONObject().put("command", "wait").put("args", JSONObject().put("idle", true).put("quietMs", 10000)))
                    .put(JSONObject().put("command", "screenshot"))), 30_000)
            }
            compose.waitUntil(5_000) {
                manager.activeNotifications.any { it.id == 1 && it.notification.actions?.any { action -> action.title == "Stop" } == true }
            }
            manager.activeNotifications.first { it.id == 1 }.notification.actions.first { it.title == "Stop" }.actionIntent.send()
            assertError("cancelled", waiting.get(5, TimeUnit.SECONDS))
            assertError("stopped", request(owner, "screenshot"))
            compose.waitUntil(5_000) {
                manager.activeNotifications.none { it.id == 1 && it.notification.actions?.any { action -> action.title == "Stop" } == true }
            }
            val status = request(owner, "status")
            assertTrue(status.getBoolean("ok"))
            assertTrue(status.getJSONObject("result").getBoolean("adbConnected"))
        } finally {
            if (bound) app.unbindService(connection)
            app.stopService(service)
        }
    }

    @Test
    fun waitsTimeoutAndStopCancelsTheOwnerWhileOtherConversationsCanResume() {
        fixture()
        val client = LocalSocket()
        client.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        val pending = JSONObject().put("id", "disconnect-test").put("owner", owner).put("command", "wait")
            .put("args", JSONObject().put("idle", true).put("quietMs", 10000)).put("timeoutMs", 30_000)
        client.outputStream.write((pending.toString() + "\n").toByteArray())
        client.outputStream.flush()
        compose.waitUntil(5_000) { when (val control = testDeviceControl().state.value) { is Readiness.Ready -> control.state.active; is Readiness.Partial -> control.state.active; Readiness.Loading, Readiness.NotSetUp -> false } }
        client.close()
        var resumed = JSONObject()
        try {
            compose.waitUntil(5_000) { request(owner, "screenshot").also { resumed = it }.getBoolean("ok") }
        } catch (error: AssertionError) {
            throw AssertionError(resumed.toString(), error)
        }
        testDeviceControl().finish(owner)
        assertError("timeout", request(owner, "wait", JSONObject().put("idle", true).put("quietMs", 10000), 250))
        testDeviceControl().finish(owner)
        compose.waitUntil(5_000) { !(when (val control = testDeviceControl().state.value) { is Readiness.Ready -> control.state.active; is Readiness.Partial -> control.state.active; Readiness.Loading, Readiness.NotSetUp -> false }) }
        val waiting = executor.submit<JSONObject> {
            request(owner, "wait", JSONObject().put("idle", true).put("quietMs", 10000), 30_000)
        }
        compose.waitUntil(5_000) { when (val control = testDeviceControl().state.value) { is Readiness.Ready -> control.state.active; is Readiness.Partial -> control.state.active; Readiness.Loading, Readiness.NotSetUp -> false } }
        val other = register()
        assertError("busy", request(other, "screenshot"))
        testDeviceControl().stop()
        assertError("cancelled", waiting.get(5, TimeUnit.SECONDS))
        assertError("stopped", request(owner, "screenshot"))
        assertTrue(request(owner, "status").getJSONObject("result").getBoolean("stopped"))
        val continued = request(other, "screenshot")
        assertTrue(continued.toString(), continued.getBoolean("ok"))
        testDeviceControl().finish(other)
        testDeviceControl().resume(owner)
        assertTrue(request(owner, "screenshot").getBoolean("ok"))
        testDeviceControl().unregister(owner)
        assertError("invalid_owner", request(owner, "status"))
    }

    @Test
    fun deviceControlCardTracksTheRealConnectionAcrossSessions() {
        val displayedOwner = mutableStateOf(owner)
        compose.setContent {
            val device by testDeviceControl().state.collectAsState()
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState(phase = ChatPhase.Ready, requiresDeviceControlAccess = when (val control = device) { is Readiness.Partial -> displayedOwner.value in control.state.accessRequiredOwners; is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> false }), providers = fixtureProvider(authenticatedModelCatalog()), credentialStatus = storedScreenCredential(), device = device)),
                onSend = {},
            )
        }
        val warning = compose.onNodeWithText("Let ${BuildConfig.APP_NAME} control your phone")
        warning.assertDoesNotExist()
        assertError("screenshot_required", request(owner, "tap", JSONObject().put("x", 1).put("y", 1)))
        warning.assertDoesNotExist()
        testDeviceControl().finish(owner)
        runBlocking { helperCoverage.disconnect().assertSuccess() }
        compose.waitUntil(10_000) { testDeviceControl().state.value !is Readiness.Ready }
        warning.assertIsDisplayed()
        assertFalse(success("status").getBoolean("connected"))
        warning.assertIsDisplayed()
        assertError("disconnected", cli("screenshot"))
        warning.assertIsDisplayed()
        val settings = compose.onNodeWithText("Set up device control")
        compose.mainClock.advanceTimeBy(15_000)
        warning.assertIsDisplayed()
        settings.performClick()
        compose.onNodeWithText("Start pairing").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        testDeviceControl().finish(owner)
        testDeviceControl().resume(owner)
        warning.assertIsDisplayed()
        val other = register()
        compose.runOnIdle { displayedOwner.value = other }
        warning.assertIsDisplayed()
        compose.runOnIdle { displayedOwner.value = owner }
        warning.assertIsDisplayed()
        connect().assertSuccess()
        compose.waitUntil(10_000) { testDeviceControl().state.value is Readiness.Ready }
        warning.assertDoesNotExist()
        compose.onNodeWithText("Open chat").performClick()
        warning.assertDoesNotExist()
        runBlocking { helperCoverage.disconnect().assertSuccess() }
        compose.waitUntil(10_000) { testDeviceControl().state.value !is Readiness.Ready }
        assertError("disconnected", cli("screenshot"))
        warning.assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        testDeviceControl().unregister(owner)
        warning.assertIsDisplayed()
    }

    @Test
    fun disconnectingAdbMakesTheRealCliReportDisconnected() {
        fixture()
        success("screenshot")
        assertTrue(success("status").getBoolean("active"))
        runBlocking { helperCoverage.disconnect().assertSuccess() }
        compose.waitUntil(10_000) { testDeviceControl().state.value !is Readiness.Ready }
        val status = success("status")
        assertFalse(status.getBoolean("connected"))
        assertFalse(status.getBoolean("active"))
        assertFalse(status.getBoolean("held"))
        assertError("disconnected", cli("screenshot"))
    }

    @Test
    fun intentsDeliverTypedExtrasCategoriesAndUrisToTheRequestedActivity() {
        val component = "${instrumentation.context.packageName}/${IntentProbeActivity::class.java.name}"
        val marker = UUID.randomUUID().toString()
        val replyAction = "com.zoffl.mybot.INTENT_PROBE.$marker"
        val args = JSONObject().put("component", component).put("package", instrumentation.context.packageName)
            .put("action", "com.zoffl.mybot.PROBE").put("data", "mybot-test://probe/path")
            .put("type", "text/plain").put("categories", JSONArray().put("category.one").put("category.two"))
            .put("extras", JSONObject().put("marker", marker).put("message", "Hello")
                .put("replyAction", replyAction).put("replyPackage", app.packageName)
                .put("enabled", true).put("count", 42).put("total", 4294967296L)
                .put("ratio", 1.25).put("empty", JSONObject.NULL))
        for (launch in listOf(args, JSONObject().put("uri",
            "intent://probe/uri#Intent;scheme=mybot-test;action=com.zoffl.mybot.URI;component=$component;S.marker=$marker-uri;S.replyAction=$replyAction;S.replyPackage=${app.packageName};end"))) {
            val arrived = CountDownLatch(1)
            var received: JSONObject? = null
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    received = JSONObject(checkNotNull(intent.getStringExtra("received")))
                    arrived.countDown()
                }
            }
            app.registerReceiver(receiver, IntentFilter(replyAction), Context.RECEIVER_EXPORTED)
            try {
                val response = request(owner, "intent", launch)
                assertTrue(response.toString(), response.getBoolean("ok"))
                assertTrue("The launched activity did not report its received intent", arrived.await(15, TimeUnit.SECONDS))
                val expectedMarker = if (launch.has("uri")) "$marker-uri" else marker
                val delivered = received!!
                assertEquals(expectedMarker, delivered.getJSONObject("extras").getJSONObject("marker").getString("value"))
                if (launch.has("uri")) {
                    assertEquals("com.zoffl.mybot.URI", delivered.getString("action"))
                    assertEquals("mybot-test://probe/uri", delivered.getString("data"))
                } else {
                    assertEquals("com.zoffl.mybot.PROBE", delivered.getString("action"))
                    assertEquals("mybot-test://probe/path", delivered.getString("data"))
                    assertEquals("text/plain", delivered.getString("type"))
                    assertEquals(listOf("category.one", "category.two"), delivered.getJSONArray("categories").let {
                        (0 until it.length()).map(it::getString)
                    })
                    val extras = delivered.getJSONObject("extras")
                    for ((name, type) in mapOf("message" to "String", "enabled" to "Boolean", "count" to "Integer",
                        "total" to "Long", "ratio" to "Double", "empty" to "null")) {
                        assertEquals(name, type, extras.getJSONObject(name).getString("type"))
                    }
                    assertEquals("Hello", extras.getJSONObject("message").getString("value"))
                    assertTrue(extras.getJSONObject("enabled").getBoolean("value"))
                    assertEquals(42, extras.getJSONObject("count").getInt("value"))
                    assertEquals(4294967296L, extras.getJSONObject("total").getLong("value"))
                    assertEquals(1.25, extras.getJSONObject("ratio").getDouble("value"), 0.0)
                    assertTrue(extras.getJSONObject("empty").isNull("value"))
                }
            } finally {
                app.unregisterReceiver(receiver)
            }
        }
    }

    @Test
    fun invalidIntentsReportErrorsAndLeaveTheCurrentScreenOpen() {
        fixture()
        for (args in listOf(
            JSONObject().put("component", "invalid"),
            JSONObject().put("categories", "category"),
            JSONObject().put("categories", JSONArray().put(7)),
            JSONObject().put("extras", JSONArray()),
            JSONObject().put("extras", JSONObject().put("nested", JSONObject())),
            JSONObject().put("action", false),
        )) {
            assertError("invalid_arguments", request(owner, "intent", args))
        }
        assertError("intent_failed", request(owner, "intent", JSONObject()
            .put("component", "${app.packageName}/com.zoffl.mybot.MissingActivity")))
        compose.onNodeWithText("More").assertIsDisplayed()
    }

    private fun tap(text: String, long: Boolean = false) {
        val frame = success("screenshot")
        var node: AccessibilityNodeInfo? = null
        compose.waitUntil(5000) {
            node = automation.windows.asSequence().mapNotNull { findText(it.root, text) }.firstOrNull()
                ?: findText(automation.rootInActiveWindow, text)
            node != null
        }
        val bounds = Rect().also(node!!::getBoundsInScreen)
        tapPoint(bounds.exactCenterX(), bounds.exactCenterY(), long, frame)
    }

    private fun findText(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        node ?: return null
        if (node.text?.toString() == text && node.isVisibleToUser) return node
        for (index in 0 until node.childCount) findText(node.getChild(index), text)?.let { return it }
        return null
    }

    private fun findDescription(node: AccessibilityNodeInfo?, description: String): AccessibilityNodeInfo? {
        node ?: return null
        if (node.contentDescription?.toString() == description && node.isVisibleToUser) return node
        for (index in 0 until node.childCount) findDescription(node.getChild(index), description)?.let { return it }
        return null
    }

    private fun tapPoint(x: Float, y: Float, long: Boolean = false, frame: JSONObject = success("screenshot")) {
        val imageX = (x / frame.getDouble("scaleX")).toInt().toString()
        val imageY = (y / frame.getDouble("scaleY")).toInt().toString()
        success(if (long) "long-press" else "tap", imageX, imageY)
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

    private fun connect() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        helperCoverage.connect(port, automation)
    }

    private fun register(): String = testDeviceControl().register(DisplayPolicy.PhysicalAllowed).also(owners::add)

    @IgnorableReturnValue
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun restoreSetting(key: String, value: String) {
        shell(if (value == "null" || value.isEmpty()) "settings delete secure $key" else "settings put secure $key $value")
    }

    @IgnorableReturnValue
    private fun success(vararg args: String): JSONObject {
        val response = cli(*args)
        assertTrue(response.toString(), response.getBoolean("ok"))
        return response.getJSONObject("result")
    }

    private fun assertError(code: String, response: JSONObject) {
        assertFalse(response.toString(), response.getBoolean("ok"))
        assertEquals(response.toString(), code, response.getJSONObject("error").getString("code"))
    }

    private fun cli(vararg args: String): JSONObject = runtime("/usr/local/bin/node", "/opt/mybot/.agents/skills/device-control/scripts/phone.mjs", *args)

    private fun runtime(vararg args: String): JSONObject {
        val child = runBlocking {
            KoinPlatform.getKoin().get<AgentProcessLauncher>()
                .launch(null, UUID.randomUUID().toString(), owner, "/workspace", args.toList()).assertSuccess()
        }
        val stdout = executor.submit<String> { child.inputStream.bufferedReader().use { it.readText() } }
        val stderr = executor.submit<String> { child.errorStream.bufferedReader().use { it.readText() } }
        try {
            val startedAt = SystemClock.uptimeMillis()
            val startedClock = compose.mainClock.currentTime
            compose.waitUntil(90_000) {
                val behind = SystemClock.uptimeMillis() - startedAt - (compose.mainClock.currentTime - startedClock)
                if (behind > 0) compose.mainClock.advanceTimeBy(behind)
                !child.isAlive
            }
            val output = stdout.get(5, TimeUnit.SECONDS).trim()
            val errors = stderr.get(5, TimeUnit.SECONDS).trim()
            assertTrue("phone output=$output stderr=$errors", output.startsWith("{"))
            val response = JSONObject(output)
            assertEquals(response.toString(), if (response.getBoolean("ok")) 0 else 1, child.exitValue())
            return response
        } finally {
            stopAgentProcess(child)
        }
    }

    private fun request(owner: String, command: String, args: JSONObject = JSONObject(), timeoutMs: Long = 10_000, onSent: (() -> Unit)? = null): JSONObject {
        return LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = (timeoutMs + 5_000).toInt()
            val request = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
                .put("command", command).put("args", args).put("timeoutMs", timeoutMs)
            socket.outputStream.write((request.toString() + "\n").toByteArray())
            socket.outputStream.flush()
            onSent?.invoke()
            JSONObject(socket.inputStream.bufferedReader().readLine())
        }
    }
}
