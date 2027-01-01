package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import com.zoffl.android.bot.util.Result
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class VirtualKeyStep(val keyCode: Int, val action: Int)

private const val VIRTUAL_KEYBOARD_NAME = "com.zoffl.android.bot.VirtualKeyboard"
private const val VIRTUAL_KEYBOARD_VENDOR_ID = 0x18d1
private const val VIRTUAL_KEYBOARD_PRODUCT_ID = 0x4d42

@SuppressLint("PrivateApi")
suspend fun createVirtualKeyboardOnDevice(device: Any, displayId: Int): Result<Closeable, DeviceError> = try {
    val configClass = Class.forName("android.hardware.input.VirtualKeyboardConfig")
    val config = buildVirtualKeyboardConfig(displayId)
    val raw = device.javaClass.getMethod("createVirtualKeyboard", configClass).invoke(device, config)
    if (raw is Closeable) Result.Success(raw)
    else Result.Failure(DeviceError("action_failed", "Android did not create the virtual keyboard."))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    currentCoroutineContext().ensureActive()
    Result.Failure(virtualKeyError(error))
} catch (error: LinkageError) {
    Result.Failure(virtualKeyError(error))
}

@SuppressLint("PrivateApi")
suspend fun sendVirtualKeySteps(keyboard: Closeable, events: List<VirtualKeyStep>) {
    val eventBuilderClass = Class.forName($$"android.hardware.input.VirtualKeyEvent$Builder")
    val eventClass = Class.forName("android.hardware.input.VirtualKeyEvent")
    val sendMethod = keyboard.javaClass.getMethod("sendKeyEvent", eventClass)
    val setKeyCode = eventBuilderClass.getMethod("setKeyCode", Int::class.javaPrimitiveType)
    val setAction = eventBuilderClass.getMethod("setAction", Int::class.javaPrimitiveType)
    val build = eventBuilderClass.getMethod("build")
    for ([keyCode, action] in events) {
        currentCoroutineContext().ensureActive()
        val builder = eventBuilderClass.getConstructor().newInstance()
        setKeyCode.invoke(builder, keyCode)
        setAction.invoke(builder, action)
        sendMethod.invoke(keyboard, build.invoke(builder))
    }
}

fun virtualKeyError(error: Throwable): DeviceError =
    DeviceError("action_failed", unwrapInvocationTarget(error).message ?: "Failed to send virtual key event.")

@SuppressLint("PrivateApi")
private fun buildVirtualKeyboardConfig(displayId: Int): Any? {
    val builderClass = Class.forName($$"android.hardware.input.VirtualKeyboardConfig$Builder")
    val builder = builderClass.getConstructor().newInstance()
    builderClass.getMethod("setInputDeviceName", String::class.java).invoke(builder, VIRTUAL_KEYBOARD_NAME)
    builderClass.getMethod("setVendorId", Int::class.javaPrimitiveType).invoke(builder, VIRTUAL_KEYBOARD_VENDOR_ID)
    builderClass.getMethod("setProductId", Int::class.javaPrimitiveType).invoke(builder, VIRTUAL_KEYBOARD_PRODUCT_ID)
    builderClass.getMethod("setAssociatedDisplayId", Int::class.javaPrimitiveType).invoke(builder, displayId)
    builderClass.getMethod("setLanguageTag", String::class.java).invoke(builder, "en-US")
    builderClass.getMethod("setLayoutType", String::class.java).invoke(builder, "qwerty")
    return builderClass.getMethod("build").invoke(builder)
}
