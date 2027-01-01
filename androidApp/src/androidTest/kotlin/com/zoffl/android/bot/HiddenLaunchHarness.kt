package com.zoffl.android.bot

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class HiddenLaunchHarness(private val helperCoverage: HiddenHelperCoverageRule) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val app = instrumentation.targetContext.applicationContext
    var automation: UiAutomation = acquireAutomation()
    val evidence by lazy { File(app.getExternalFilesDir(null), "hidden-launch-proof").apply { mkdirs() } }

    private fun acquireAutomation(): UiAutomation =
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).apply {
            serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        }

    fun <T> withoutAutomation(displayId: Int, block: () -> T): T {
        UiAutomation::class.java.getMethod("destroy").invoke(automation)
        return try {
            block()
        } finally {
            automation = acquireAutomation()
            await { automation.windowsOnAllDisplays[displayId].orEmpty().isNotEmpty() }
        }
    }

    fun await(predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (!predicate()) {
            assertTrue("Timed out waiting for Android state", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(100)
        }
    }

    suspend fun connect(port: Int) = helperCoverage.connect(port, automation)

    fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (index in 0 until node.childCount) find(node.getChild(index), predicate)?.let { return it }
        return null
    }

    fun displayNode(displayId: Int, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        automation.clearCache()
        return automation.windowsOnAllDisplays[displayId].orEmpty().asSequence()
            .mapNotNull { find(it.root, predicate) }.firstOrNull()
    }

    fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var target: AccessibilityNodeInfo? = node
        while (target != null) {
            if (target.isClickable && target.isEnabled) return target
            target = target.parent
        }
        return null
    }

    fun tapHidden(owner: String, displayId: Int, predicate: (AccessibilityNodeInfo) -> Boolean) {
        val node = checkNotNull(displayNode(displayId, predicate))
        val bounds = Rect().also(node::getBoundsInScreen)
        val image = success(owner, "screenshot")
        success(owner, "tap", JSONObject().put("screenshotId", image.getString("screenshotId"))
            .put("x", bounds.exactCenterX() / image.getDouble("scaleX"))
            .put("y", bounds.exactCenterY() / image.getDouble("scaleY")))
    }

    fun assertMainAppVisible() {
        assertTrue("${BuildConfig.APP_NAME} must remain visible on display 0", displayNode(0) {
            it.packageName?.toString() == app.packageName && it.text?.toString() == "Android debugging"
        } != null)
    }

    fun cleanupFixtures() {
        val result = shell("am start -W -f 0x18000000 -n ${instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity --ez cleanup true")
        assertFalse(result, result.contains("Error:"))
        await { !Regex("(?:cmp=|mActivityComponent=)${Regex.escape(instrumentation.context.packageName)}/com\\.zoffl\\.android\\.bot\\.HiddenLaunchActivity\\b")
            .containsMatchIn(shell("dumpsys activity activities")) }
    }

    fun assertMainScreenPreserved() {
        val before = BitmapFactory.decodeFile(evidence.resolve("main-before.png").absolutePath)
        val after = BitmapFactory.decodeFile(evidence.resolve("main-during-hidden.png").absolutePath)
        try {
            assertEquals(before.width, after.width)
            assertEquals(before.height, after.height)
            val top = before.height / 8
            val height = before.height * 3 / 4
            val expected = IntArray(before.width * height)
            val actual = IntArray(expected.size)
            before.getPixels(expected, 0, before.width, 0, top, before.width, height)
            after.getPixels(actual, 0, after.width, 0, top, after.width, height)
            assertTrue("Hidden controls changed the main screen", expected.indices.count { expected[it] != actual[it] } <= expected.size / 1000)
        } finally {
            before.recycle()
            after.recycle()
        }
    }

    fun capture(name: String) {
        var bitmap = checkNotNull(automation.takeScreenshot())
        val deadline = SystemClock.uptimeMillis() + 5000
        val settle = name == "main-before" || name == "main-during-hidden" || name == "home" || name == "recents"
        var stable = 0
        while (settle && stable < 3 && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(200)
            val next = checkNotNull(automation.takeScreenshot())
            stable = if (bitmap.sameAs(next)) stable + 1 else 0
            bitmap.recycle()
            bitmap = next
        }
        try {
            if (settle) assertEquals("The screenshot did not settle", 3, stable)
            evidence.resolve("$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    fun restore(key: String, value: String) {
        shell(if (value.isEmpty() || value == "null") "settings delete secure $key" else "settings put secure $key $value")
    }

    fun success(owner: String, command: String, args: JSONObject = JSONObject()): JSONObject {
        val response = request(owner, command, args)
        assertTrue(response.toString(), response.getBoolean("ok"))
        return response.getJSONObject("result")
    }

    fun assertError(code: String, response: JSONObject) {
        assertFalse(response.toString(), response.getBoolean("ok"))
        assertEquals(response.toString(), code, response.getJSONObject("error").getString("code"))
    }

    fun request(owner: String, command: String, args: JSONObject = JSONObject(), timeoutMs: Long = 10_000, onSent: (() -> Unit)? = null): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        socket.soTimeout = (timeoutMs + 5_000).toInt()
        val payload = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
            .put("command", command).put("args", args).put("timeoutMs", timeoutMs)
        socket.outputStream.write((payload.toString() + "\n").toByteArray())
        socket.outputStream.flush()
        onSent?.invoke()
        JSONObject(socket.inputStream.bufferedReader().readLine())
    }
}
