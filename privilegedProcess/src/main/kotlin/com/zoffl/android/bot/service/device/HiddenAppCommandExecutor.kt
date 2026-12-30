package com.zoffl.android.bot.service.device

import android.view.Display
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenCommandAction
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.InstalledApps
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.deviceErrorFromThrowable
import com.zoffl.android.bot.stateful.device.HiddenAppOwners
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import kotlinx.coroutines.CancellationException

class HiddenAppCommandExecutor(
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplaySession,
    private val input: HiddenInputController,
    private val textInput: HiddenTextInputController,
    private val installedApps: InstalledApps,
    private val owners: HiddenAppOwners,
) {
    suspend fun execute(request: HiddenProtocolRequest.Command, appPackage: String): HiddenProtocolReply {
        val errorCode = if (request.action is HiddenCommandAction.HiddenLaunch) "hidden_launch_failed" else "adb_failed"
        return try {
            dispatchCommand(request, appPackage)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            HiddenProtocolReply.Failure(request.id, deviceErrorFromThrowable(error, errorCode))
        } catch (error: LinkageError) {
            HiddenProtocolReply.Failure(request.id, deviceErrorFromThrowable(error, errorCode))
        }
    }

    private suspend fun dispatchCommand(
        request: HiddenProtocolRequest.Command,
        appPackage: String,
    ): HiddenProtocolReply = when (val action = request.action) {
        HiddenCommandAction.Ping -> HiddenProtocolReply.SuccessEmpty(request.id)
        HiddenCommandAction.ReleaseOwner -> releaseOwner(request.id, request.owner)
        is HiddenCommandAction.BindOwner ->
            owners.bind(request.owner, action.policy).toReply(request.id) { HiddenProtocolReply.SuccessEmpty(request.id) }
        else -> dispatchRegisteredOwner(request.id, request.owner, action, appPackage)
    }

    private suspend fun releaseOwner(id: String, owner: String): HiddenProtocolReply {
        owners.validateOwner(owner).handleFailure { return failureReply(id, it) }
        displays.releaseOwner(owner)
        return HiddenProtocolReply.SuccessEmpty(id)
    }

    private suspend fun dispatchRegisteredOwner(
        id: String,
        owner: String,
        action: HiddenCommandAction,
        appPackage: String,
    ): HiddenProtocolReply {
        val policy = owners.requirePolicy(owner).getOrElse { return failureReply(id, it) }
        if (action is HiddenCommandAction.QueryApps) {
            return installedApps.query(action.query).toReply(id) { HiddenProtocolReply.Apps(id, it) }
        }
        val virtualOnly = policy == DisplayPolicy.VirtualOnly
        if (virtualOnly && isBlockedInVirtualOnly(action)) {
            return failureReply(id, DeviceError("policy_denied", "Only virtual app actions are available."))
        }
        return executeControlledAction(id, owner, virtualOnly, action, appPackage)
    }

    private fun isBlockedInVirtualOnly(action: HiddenCommandAction): Boolean = when (action) {
        is HiddenCommandAction.VisibleLaunch -> true
        is HiddenCommandAction.Press -> action.action != "back"
        else -> false
    }

    private suspend fun executeControlledAction(
        id: String,
        owner: String,
        virtualOnly: Boolean,
        action: HiddenCommandAction,
        appPackage: String,
    ): HiddenProtocolReply = when (action) {
        is HiddenCommandAction.HiddenLaunch -> executeHiddenLaunch(id, owner, action.spec)
        is HiddenCommandAction.VisibleLaunch -> executeVisibleLaunch(id, owner, action.spec)
        is HiddenCommandAction.DescribeDisplay -> executeDescribeDisplay(id, owner, virtualOnly, action)
        is HiddenCommandAction.CaptureDisplay -> executeCaptureDisplay(id, owner, virtualOnly, action)
        else -> executeInputAction(id, owner, virtualOnly, action, appPackage)
    }

    private suspend fun executeDescribeDisplay(
        id: String,
        owner: String,
        virtualOnly: Boolean,
        action: HiddenCommandAction.DescribeDisplay,
    ): HiddenProtocolReply =
        displays.describeDisplay(owner, action.expectedGeneration, virtualOnly).toReply(id) { HiddenProtocolReply.Display(id, it) }

    private suspend fun executeCaptureDisplay(
        id: String,
        owner: String,
        virtualOnly: Boolean,
        action: HiddenCommandAction.CaptureDisplay,
    ): HiddenProtocolReply =
        displays.captureDisplay(owner, action.expectedGeneration, virtualOnly).toReply(id) { HiddenProtocolReply.Capture(id, it) }

    private suspend fun executeInputAction(
        id: String,
        owner: String,
        virtualOnly: Boolean,
        action: HiddenCommandAction,
        appPackage: String,
    ): HiddenProtocolReply = when (action) {
        is HiddenCommandAction.Invalid -> failureReply(id, action.error)
        else -> executePerformedInput(id, owner, virtualOnly, action, appPackage)
    }

    private suspend fun executePerformedInput(
        id: String,
        owner: String,
        virtualOnly: Boolean,
        action: HiddenCommandAction,
        appPackage: String,
    ): HiddenProtocolReply =
        performInput(owner, virtualOnly, action, appPackage).toReply(id) { HiddenProtocolReply.Performed(id) }

    private suspend fun executeHiddenLaunch(
        id: String,
        owner: String,
        specResult: Result<IntentLaunchSpec, DeviceError>,
    ): HiddenProtocolReply {
        val spec = specResult.getOrElse { return failureReply(id, it) }
        return displays.launchOnVirtualDisplay(owner, spec).toReply(id) { HiddenProtocolReply.Launch(id, it) }
    }

    private suspend fun executeVisibleLaunch(
        id: String,
        owner: String,
        specResult: Result<IntentLaunchSpec, DeviceError>,
    ): HiddenProtocolReply {
        val spec = specResult.getOrElse { return failureReply(id, it.copy(code = "intent_failed")) }
        tasks.startActivity(spec, Display.DEFAULT_DISPLAY).handleFailure { return failureReply(id, it) }
        displays.releaseOwner(owner)
        return HiddenProtocolReply.Performed(id)
    }

    private suspend fun performInput(
        owner: String,
        virtualOnly: Boolean,
        action: HiddenCommandAction,
        appPackage: String,
    ): Result<Unit, DeviceError> = when (action) {
        is HiddenCommandAction.Swipe -> input.swipe(
            owner, action.expectedGeneration, virtualOnly, action.expectedGeometry,
            action.x, action.y, action.x2, action.y2, action.durationMs,
        )
        is HiddenCommandAction.Press -> input.press(
            owner, action.expectedGeneration, virtualOnly, action.expectedGeometry, action.action,
        )
        is HiddenCommandAction.TypeText -> textInput.typeText(
            owner, action.expectedGeneration, virtualOnly, action.expectedGeometry,
            action.lease, action.text, appPackage,
        )
        is HiddenCommandAction.EditorAction -> textInput.performEditorAction(
            owner, action.expectedGeneration, virtualOnly, action.expectedGeometry,
            action.lease, appPackage,
        )
        else -> Result.Failure(DeviceError("invalid_arguments", "Unsupported operation."))
    }

    private fun <T> Result<T, DeviceError>.toReply(id: String, onSuccess: (T) -> HiddenProtocolReply): HiddenProtocolReply =
        fold(onSuccess) { failureReply(id, it) }

    private fun failureReply(id: String, error: DeviceError): HiddenProtocolReply.Failure =
        HiddenProtocolReply.Failure(id, error)
}
