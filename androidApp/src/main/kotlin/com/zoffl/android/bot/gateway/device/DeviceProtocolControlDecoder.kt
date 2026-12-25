package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlinx.serialization.Serializable

@Serializable
private data class WireBatchActionHeader(
    val command: ExplicitString = ABSENT_STRING,
    val timeoutMs: ExplicitLong = ABSENT_LONG,
)

@Serializable
private data class WireHiddenFlagArgs(
    val hidden: ExplicitBoolean = ABSENT_BOOLEAN,
)

@Serializable
private data class WireTapRequestArgs(
    val x: ExplicitFloat = ABSENT_FLOAT,
    val y: ExplicitFloat = ABSENT_FLOAT,
    val screenshotId: ExplicitString = ABSENT_STRING,
    val durationMs: ExplicitInt = ABSENT_INT,
)

@Serializable
private data class WireSwipeRequestArgs(
    val x1: ExplicitFloat = ABSENT_FLOAT,
    val y1: ExplicitFloat = ABSENT_FLOAT,
    val x2: ExplicitFloat = ABSENT_FLOAT,
    val y2: ExplicitFloat = ABSENT_FLOAT,
    val screenshotId: ExplicitString = ABSENT_STRING,
    val durationMs: ExplicitInt = ABSENT_INT,
)

@Serializable
private data class WireTypeRequestArgs(
    val value: ExplicitString = ABSENT_STRING,
)

@Serializable
private data class WirePressRequestArgs(
    val action: ExplicitString = ABSENT_STRING,
)

@Serializable
private data class WireWaitRequestArgs(
    val idle: ExplicitBoolean = ABSENT_BOOLEAN,
    val quietMs: ExplicitInt = ABSENT_INT,
)

private data class ParsedBatchActionHeader(
    val command: String,
    val subArgs: String,
    val timeoutMs: Long,
)

private fun isValidBatchSize(size: Int): Boolean = size in 1..22

fun parseDeviceBatch(argsJson: String, batchTimeout: Long): Result<IncomingDeviceOperation, DeviceError> {
    val actions = extractBatchActions(argsJson).getOrElse { return Result.Failure(it) }
    val steps = parseBatchSteps(actions, batchTimeout).getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.Batch(steps))
}

private fun extractBatchActions(argsJson: String): Result<List<String>, DeviceError> {
    val actionsJson = extractTopLevelJsonField(argsJson, "actions") ?: return invalidDeviceArgument("batch requires an actions array.")
    val actions = extractJsonArrayElements(actionsJson) ?: return invalidDeviceArgument("batch requires an actions array.")
    if (!isValidBatchSize(actions.size)) return invalidDeviceArgument("A batch requires between 1 and 22 actions.")
    return Result.Success(actions)
}

private fun parseBatchSteps(actions: List<String>, batchTimeout: Long): Result<List<BatchStep>, DeviceError> {
    var remaining = batchTimeout
    val steps = ArrayList<BatchStep>(actions.size)
    for (entry in actions) {
        val step = parseBatchStep(entry, remaining).getOrElse { return Result.Failure(it) }
        remaining -= step.timeoutMs
        steps.add(step)
    }
    return Result.Success(steps)
}

private fun parseBatchStep(entry: String, remainingTimeout: Long): Result<BatchStep, DeviceError> {
    val header = parseBatchActionHeader(entry).getOrElse { return Result.Failure(it) }
    if (header.timeoutMs > remainingTimeout) return invalidDeviceArgument("Batch action timeouts exceed the batch timeout.")
    return buildBatchStep(header)
}

private fun buildBatchStep(header: ParsedBatchActionHeader): Result<BatchStep, DeviceError> {
    val parsed = parseDeviceControl(header.command, header.subArgs).getOrElse { return Result.Failure(it) }
    return Result.Success(BatchStep(parsed.first, parsed.second, header.timeoutMs))
}

private fun parseBatchActionHeader(entry: String): Result<ParsedBatchActionHeader, DeviceError> {
    val header = decodeBatchActionHeader(entry).getOrElse { return Result.Failure(it) }
    val command = header.command.orNull() ?: return invalidDeviceArgument("Each batch action requires a command.")
    return buildParsedBatchHeader(entry, command, header)
}

private fun buildParsedBatchHeader(
    entry: String,
    command: String,
    header: WireBatchActionHeader,
): Result<ParsedBatchActionHeader, DeviceError> {
    val subArgs = extractBatchActionSubArgs(entry).getOrElse { return Result.Failure(it) }
    val timeout = validateBatchActionTimeout(header).getOrElse { return Result.Failure(it) }
    return Result.Success(ParsedBatchActionHeader(command, subArgs, timeout))
}

private fun decodeBatchActionHeader(entry: String): Result<WireBatchActionHeader, DeviceError> {
    if (topLevelJsonKeys(entry) == null) return invalidDeviceArgument("Each batch action must be an object.")
    rejectQuotedDeviceField(entry, "timeoutMs").getOrElse { return Result.Failure(it) }
    return captureResult({ DeviceError("invalid_arguments", "Invalid batch action.") }) {
        appJson.decodeFromString<WireBatchActionHeader>(entry)
    }
}

private fun extractBatchActionSubArgs(entry: String): Result<String, DeviceError> {
    val subArgs = extractTopLevelJsonField(entry, "args") ?: "{}"
    if (topLevelJsonKeys(subArgs) == null) return invalidDeviceArgument("Action args must be an object.")
    return Result.Success(subArgs)
}

private fun validateBatchActionTimeout(header: WireBatchActionHeader): Result<Long, DeviceError> {
    val timeout = header.timeoutMs.orNull() ?: 10_000L
    if (!isValidDeviceRequestTimeout(timeout)) return invalidDeviceArgument("Action timeoutMs must be between 1 and 120000.")
    return Result.Success(timeout)
}

private fun controlStepParsers(): Map<String, (String, Set<String>) -> Result<ControlStep, DeviceError>> = mapOf(
    "intent" to { argsJson, _ -> parseIntentControlStep(argsJson) },
    "screenshot" to { _, _ -> Result.Success(ControlStep.Screenshot) },
    "tap" to { argsJson, _ -> parseTapStep("tap", argsJson) },
    "long-press" to { argsJson, _ -> parseTapStep("long-press", argsJson) },
    "swipe" to { argsJson, _ -> parseSwipeStep(argsJson) },
    "type" to { argsJson, _ -> parseTypeStep(argsJson) },
    "editor-action" to { _, keys -> parseEditorActionStep(keys) },
    "press" to { argsJson, _ -> parsePressStep(argsJson) },
    "wait" to { argsJson, _ -> parseWaitStep(argsJson) },
)

fun parseDeviceControl(command: String, argsJson: String): Result<Pair<ControlStep, Boolean?>, DeviceError> {
    val keys = validateControlKeys(argsJson).getOrElse { return Result.Failure(it) }
    val hidden = decodeHiddenFlag(argsJson).getOrElse { return Result.Failure(it) }
    return parseControlStepWithHidden(command, argsJson, keys, hidden)
}

private fun validateControlKeys(argsJson: String): Result<Set<String>, DeviceError> {
    val keys = topLevelJsonKeys(argsJson) ?: return invalidDeviceArgument("Invalid arguments.")
    rejectDeviceSelectorFields(keys).getOrElse { return Result.Failure(it) }
    return Result.Success(keys)
}

private fun decodeHiddenFlag(argsJson: String): Result<Boolean?, DeviceError> {
    rejectQuotedDeviceField(argsJson, "hidden").getOrElse { return Result.Failure(it) }
    return captureResult({ DeviceError("invalid_arguments", "hidden must be a boolean") }) {
        appJson.decodeFromString<WireHiddenFlagArgs>(argsJson).hidden.orNull()
    }
}

private fun parseControlStepWithHidden(
    command: String,
    argsJson: String,
    keys: Set<String>,
    hidden: Boolean?,
): Result<Pair<ControlStep, Boolean?>, DeviceError> {
    val parser = controlStepParsers()[command]
        ?: return Result.Failure(DeviceError("unknown_command", "Unknown device command $command"))
    val step = parser(argsJson, keys).getOrElse { return Result.Failure(it) }
    return Result.Success(step to hidden)
}

private fun parseIntentControlStep(argsJson: String): Result<ControlStep, DeviceError> {
    val spec = decodeDeviceIntentSpecJson(argsJson).getOrElse { return Result.Failure(it) }
    return Result.Success(ControlStep.LaunchIntent(spec))
}

private fun parseTypeStep(argsJson: String): Result<ControlStep, DeviceError> {
    val args = captureResult({ DeviceError("invalid_arguments", "value must be a string.") }) {
        appJson.decodeFromString<WireTypeRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val value = args.value.orNull() ?: return invalidDeviceArgument("type requires value")
    return Result.Success(ControlStep.TypeText(value))
}

private fun parseEditorActionStep(keys: Set<String>): Result<ControlStep, DeviceError> =
    if ("action" in keys) invalidDeviceArgument("editor-action invokes the element's current IME action")
    else Result.Success(ControlStep.EditorAction)

private fun parsePressStep(argsJson: String): Result<ControlStep, DeviceError> {
    val args = captureResult({ DeviceError("invalid_arguments", "action must be a string.") }) {
        appJson.decodeFromString<WirePressRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val action = args.action.orNull() ?: return invalidDeviceArgument("press requires action")
    return Result.Success(ControlStep.Press(action))
}

private fun parseTapStep(command: String, argsJson: String): Result<ControlStep, DeviceError> {
    rejectQuotedDeviceField(argsJson, "x", "y", "durationMs").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid gesture arguments.") }) {
        appJson.decodeFromString<WireTapRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val x = validateCoord(args.x.orNull(), "x").getOrElse { return Result.Failure(it) }
    val y = validateCoord(args.y.orNull(), "y").getOrElse { return Result.Failure(it) }
    val dur = args.durationMs.orNull()
    if (dur != null && dur !in 1..5000) return invalidDeviceArgument("Invalid durationMs")
    return Result.Success(
        if (command == "tap") ControlStep.Tap(x, y, args.screenshotId.orNull(), dur)
        else ControlStep.LongPress(x, y, args.screenshotId.orNull(), dur),
    )
}

private fun parseSwipeStep(argsJson: String): Result<ControlStep, DeviceError> {
    rejectQuotedDeviceField(argsJson, "x1", "y1", "x2", "y2", "durationMs").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid swipe arguments.") }) {
        appJson.decodeFromString<WireSwipeRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val x1 = validateCoord(args.x1.orNull(), "x1").getOrElse { return Result.Failure(it) }
    val y1 = validateCoord(args.y1.orNull(), "y1").getOrElse { return Result.Failure(it) }
    val x2 = validateCoord(args.x2.orNull(), "x2").getOrElse { return Result.Failure(it) }
    val y2 = validateCoord(args.y2.orNull(), "y2").getOrElse { return Result.Failure(it) }
    val dur = args.durationMs.orNull()
    if (dur != null && dur !in 1..5000) return invalidDeviceArgument("Invalid durationMs")
    return Result.Success(ControlStep.Swipe(x1, y1, x2, y2, args.screenshotId.orNull(), dur))
}

private fun parseWaitStep(argsJson: String): Result<ControlStep, DeviceError> {
    rejectQuotedDeviceField(argsJson, "idle", "quietMs").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid wait arguments.") }) {
        appJson.decodeFromString<WireWaitRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    if (args.idle.orNull() != true) return Result.Failure(DeviceError("disabled", "Only idle waits are available"))
    val quietMs = args.quietMs.orNull() ?: 500
    if (quietMs !in 50..10000) return invalidDeviceArgument("Invalid quietMs")
    return Result.Success(ControlStep.Wait(quietMs))
}

private fun validateCoord(value: Float?, name: String): Result<Float, DeviceError> =
    if (value != null && value.isFinite() && value >= 0f) Result.Success(value) else invalidDeviceArgument("Invalid coordinate $name")
