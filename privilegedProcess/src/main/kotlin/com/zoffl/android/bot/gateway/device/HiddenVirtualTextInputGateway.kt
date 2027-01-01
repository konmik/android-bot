package com.zoffl.android.bot.gateway.device

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.runQuietly
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class VirtualTextActionOutcome {
    Performed,
    Rejected,
    NotFound,
}

private const val FOCUS_POLL_TIMEOUT_MS = 500L
private const val FOCUS_POLL_INTERVAL_MS = 50L
private const val AUTOMATION_CONNECT_TIMEOUT_MS = 3_000L

class HiddenVirtualTextInputGateway(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    private val automationMutex = Mutex()

    suspend fun trySetText(displayId: Int, deadlineMs: Long, text: String): Result<VirtualTextActionOutcome, DeviceError> =
        withConnectedAutomation(displayId, deadlineMs) { node ->
            performSetText(node, text)
        }

    suspend fun tryEditorAction(displayId: Int, deadlineMs: Long): Result<VirtualTextActionOutcome, DeviceError> =
        withConnectedAutomation(displayId, deadlineMs) { node ->
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

    private suspend fun withConnectedAutomation(
        displayId: Int,
        deadlineMs: Long,
        perform: (AccessibilityNodeInfo) -> Boolean,
    ): Result<VirtualTextActionOutcome, DeviceError> = withContext(dispatchers.io) {
        automationMutex.withLock { runAutomationSessionLocked(displayId, deadlineMs, perform) }
    }

    private suspend fun runAutomationSessionLocked(
        displayId: Int,
        deadlineMs: Long,
        perform: (AccessibilityNodeInfo) -> Boolean,
    ): Result<VirtualTextActionOutcome, DeviceError> {
        currentCoroutineContext().ensureActive()
        val physical = defaultDisplay()
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        return runWithAutomationClient(physical, displayId, deadlineMs, perform)
    }

    private suspend fun runWithAutomationClient(
        physical: Display,
        displayId: Int,
        deadlineMs: Long,
        perform: (AccessibilityNodeInfo) -> Boolean,
    ): Result<VirtualTextActionOutcome, DeviceError> {
        var client: UiAutomation? = null
        return try {
            client = createAutomationClient(physical)
            executeInAutomationConnection(client, displayId, deadlineMs, perform)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            Result.Failure(automationError(error))
        } catch (error: LinkageError) {
            Result.Failure(automationError(error))
        } finally {
            closeAutomationClient(client)
        }
    }

    private suspend fun executeInAutomationConnection(
        client: UiAutomation,
        displayId: Int,
        deadlineMs: Long,
        perform: (AccessibilityNodeInfo) -> Boolean,
    ): Result<VirtualTextActionOutcome, DeviceError> = withCancellationAbort({ destroyQuietly(client) }) {
        connectAndConfigureAutomation(client)
        executeActionOnFocusedNode(client, displayId, deadlineMs, perform)
    }

    private suspend fun closeAutomationClient(client: UiAutomation?) {
        if (client == null) return
        withContext(NonCancellable + dispatchers.io) { destroyQuietly(client) }
    }

    private suspend fun executeActionOnFocusedNode(
        client: UiAutomation,
        displayId: Int,
        deadlineMs: Long,
        perform: (AccessibilityNodeInfo) -> Boolean,
    ): Result<VirtualTextActionOutcome, DeviceError> {
        val node = awaitFocusedEditableNode(client, displayId, deadlineMs)
            .getOrElse { return Result.Failure(it) }
            ?: return Result.Success(VirtualTextActionOutcome.NotFound)
        return Result.Success(
            if (perform(node)) VirtualTextActionOutcome.Performed else VirtualTextActionOutcome.Rejected,
        )
    }

    private fun performSetText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private suspend fun awaitFocusedEditableNode(
        client: UiAutomation,
        displayId: Int,
        deadlineMs: Long,
    ): Result<AccessibilityNodeInfo?, DeviceError> {
        val now = SystemClock.uptimeMillis()
        if (now >= deadlineMs) return expiredInputLeaseError()
        val waitUntil = minOf(deadlineMs, now + FOCUS_POLL_TIMEOUT_MS)
        return pollForFocusedEditableNode(client, displayId, deadlineMs, waitUntil)
    }

    private suspend fun pollForFocusedEditableNode(
        client: UiAutomation,
        displayId: Int,
        deadlineMs: Long,
        waitUntil: Long,
    ): Result<AccessibilityNodeInfo?, DeviceError> {
        while (true) {
            currentCoroutineContext().ensureActive()
            findFocusedEditableNode(client.windowsOnAllDisplays[displayId].orEmpty())?.let {
                return Result.Success(it)
            }
            val now = SystemClock.uptimeMillis()
            if (now >= deadlineMs) return expiredInputLeaseError()
            if (now >= waitUntil) return Result.Success(null)
            delay(FOCUS_POLL_INTERVAL_MS.milliseconds)
        }
    }

    private fun findFocusedEditableNode(windows: List<AccessibilityWindowInfo>): AccessibilityNodeInfo? {
        val ordered = windows.sortedWith(
            compareByDescending<AccessibilityWindowInfo> { it.isFocused }.thenByDescending { it.layer },
        )
        for (window in ordered) {
            val focused = findFocusedNodeInWindow(window) ?: continue
            return if (isEditableInputNode(focused)) focused else null
        }
        return null
    }

    private fun findFocusedNodeInWindow(window: AccessibilityWindowInfo): AccessibilityNodeInfo? {
        val root = window.root ?: return null
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFocusedNodeDepthFirst(root)
    }

    private fun findFocusedNodeDepthFirst(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocused) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findFocusedNodeDepthFirst(child)?.let { return it }
        }
        return null
    }

    private fun isEditableInputNode(node: AccessibilityNodeInfo): Boolean =
        node.isEditable && node.isEnabled

    @SuppressLint("PrivateApi")
    private fun createAutomationClient(physical: Display): UiAutomation {
        val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
        return UiAutomation::class.java
            .getConstructor(Context::class.java, Class.forName("android.app.IUiAutomationConnection"))
            .newInstance(context.createDisplayContext(physical), connection)
    }

    @SuppressLint("PrivateApi")
    private fun connectAndConfigureAutomation(client: UiAutomation) {
        UiAutomation::class.java
            .getMethod("connectWithTimeout", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .invoke(client, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, AUTOMATION_CONNECT_TIMEOUT_MS)
        client.serviceInfo = client.serviceInfo.apply {
            flags = flags or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
    }

    @SuppressLint("PrivateApi")
    private fun destroyQuietly(client: UiAutomation?) {
        if (client == null) return
        runQuietly { UiAutomation::class.java.getMethod("destroy").invoke(client) }
    }

    private fun defaultDisplay(): Display? =
        context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    private fun automationError(error: Throwable): DeviceError {
        val cause = unwrapInvocationTarget(error)
        return DeviceError("adb_failed", cause.message ?: "Virtual text input automation failed.")
    }

    private fun expiredInputLeaseError(): Result<AccessibilityNodeInfo?, DeviceError> =
        Result.Failure(DeviceError("cancelled", "The input lease expired before the editor was ready."))
}
