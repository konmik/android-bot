package com.zoffl.android.bot.gateway.device

import android.content.ComponentName
import android.os.Build
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map

data class InputMethodSettings(
    val currentInputMethod: String,
    val previousInputMethod: String,
    val enabledInputMethods: String,
)

class HiddenInputMethodGateway(
    private val shell: HiddenShell,
) {
    fun isBotInputMethod(appPackage: String, inputMethod: String): Boolean =
        inputMethodFor(appPackage) == inputMethod

    suspend fun readSettings(appPackage: String): Result<InputMethodSettings, DeviceError> {
        val current = readSecureSetting("default_input_method").getOrElse { return Result.Failure(it) }
        val previous = resolvePreviousInputMethod(appPackage, current).getOrElse { return Result.Failure(it) }
        val enabled = readSecureSetting("enabled_input_methods").getOrElse { return Result.Failure(it) }
        return Result.Success(InputMethodSettings(current, previous, enabled))
    }

    suspend fun activate(appPackage: String, currentInputMethod: String): Result<Unit, DeviceError> {
        val inputMethod = inputMethodFor(appPackage)
        shell.run("ime", "enable", inputMethod).handleFailure { return Result.Failure(it) }
        if (inputMethod != currentInputMethod) {
            shell.run("ime", "set", inputMethod).handleFailure { return Result.Failure(it) }
        }
        return Result.Success(Unit)
    }

    suspend fun restore(
        appPackage: String,
        previousInputMethod: String,
        enabledInputMethods: String,
    ): Result<Unit, DeviceError> {
        val inputMethod = inputMethodFor(appPackage)
        val restoreDefault = restoreDefaultInputMethod(inputMethod, previousInputMethod)
        val disableResult = disableInputMethodIfUnused(inputMethod, enabledInputMethods)
        return restoreDefault.flatMap { disableResult }
    }

    private suspend fun restoreDefaultInputMethod(
        inputMethod: String,
        previousInputMethod: String,
    ): Result<Unit, DeviceError> {
        if (previousInputMethod.isEmpty() || previousInputMethod == "null") return Result.Success(Unit)
        val current = readSecureSetting("default_input_method").getOrElse { return Result.Failure(it) }
        if (inputMethod != current) return Result.Success(Unit)
        return shell.run("ime", "set", previousInputMethod).map {}
    }

    private suspend fun disableInputMethodIfUnused(
        inputMethod: String,
        enabledInputMethods: String,
    ): Result<Unit, DeviceError> {
        if (enabledInputMethods.split(":").contains(inputMethod)) return Result.Success(Unit)
        return shell.run("ime", "disable", inputMethod).map {}
    }

    private suspend fun readSecureSetting(key: String): Result<String, DeviceError> =
        shell.run("settings", "get", "secure", key).map { it.trim() }

    private suspend fun resolvePreviousInputMethod(
        appPackage: String,
        currentInputMethod: String,
    ): Result<String, DeviceError> {
        if (inputMethodFor(appPackage) != currentInputMethod || Build.VERSION.SDK_INT < 35) {
            return Result.Success(currentInputMethod)
        }
        val saved = readSecureSetting("default_device_input_method").getOrElse { return Result.Failure(it) }
        return Result.Success(if (saved.isNotEmpty() && saved != "null") saved else currentInputMethod)
    }

    private fun inputMethodFor(appPackage: String): String =
        ComponentName(appPackage, IME_CLASS_NAME).flattenToShortString()

    private companion object {
        const val IME_CLASS_NAME = "com.zoffl.android.bot.AdbInputMethod"
    }
}
