package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import java.io.BufferedReader
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

enum class AdbAuthorization { Unknown, Accepted, PairingRequired }

sealed interface AdbTransportStatus {
    data class Disconnected(val authorization: AdbAuthorization = AdbAuthorization.Unknown) : AdbTransportStatus
    data class Connecting(val authorization: AdbAuthorization = AdbAuthorization.Unknown) : AdbTransportStatus
    data class Connected(val authorization: AdbAuthorization = AdbAuthorization.Accepted) : AdbTransportStatus
}

val AdbTransportStatus.authorization: AdbAuthorization
    get() = when (this) {
        is AdbTransportStatus.Disconnected -> authorization
        is AdbTransportStatus.Connecting -> authorization
        is AdbTransportStatus.Connected -> authorization
    }

data class AdbTakeoverEvent(val owner: String, val targetGeneration: Long)

sealed interface AdbPreviewEvent {
    data object Inactive : AdbPreviewEvent
    data class Active(
        val width: Int,
        val height: Int,
    ) : AdbPreviewEvent
}

@Serializable
data class HelperReconnectEndpoint(val port: Int, val secret: String)

@Serializable
data class WireAdbRequest<T>(val id: String, val owner: String, val operation: String, val args: T)

@Serializable
data class WireCancelAdbRequest(val id: String, val operation: String = "cancel")

@Serializable
data class WireEmptyAdbArgs(val unused: Unit? = null)

@Serializable
data class WireBindOwnerArgs(val policy: String)

@Serializable
data class WirePreviewArgs(val enabled: Boolean)

@Serializable
data class WireVirtualScreenPolicyArgs(val alwaysOn: Boolean)

@Serializable
data class WireTargetArgs(@EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null)

@Serializable
data class WireSwipeArgs(
    val x: Float,
    val y: Float,
    val x2: Float,
    val y2: Float,
    val durationMs: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val rotation: Int,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
)

@Serializable
data class WirePressArgs(
    val action: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
)

@Serializable
data class WireTypeArgs(
    val value: String,
    val inputOwner: String,
    val inputLease: String,
    val inputDeadline: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
)

@Serializable
data class WireEditorActionArgs(
    val inputOwner: String,
    val inputLease: String,
    val inputDeadline: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
)

@Serializable
data class WireAppsArgs(@EncodeDefault(EncodeDefault.Mode.NEVER) val query: String? = null)

@Serializable
data class WireUnlockScreenArgs(val kind: String, val secret: String)

@Serializable
data class WireHelperReadyEvent(
    val event: String? = null,
    val message: String? = null,
    val sourceDir: String? = null,
    val reconnectPort: Int? = null,
    val reconnectSecret: String? = null,
)

@Serializable
data class WireHelperIncomingEvent(
    val event: String? = null,
    val owner: String? = null,
    val generation: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val id: String? = null,
)

@Serializable
private data class WireDisplayGeometryResult(
    val displayId: Int,
    val rotation: Int,
    val screenWidth: Int,
    val screenHeight: Int,
)

@Serializable
private data class WireLaunchTaskIdResult(val taskId: Int? = null)

@Serializable
private data class WireCaptureResult(
    val width: Int,
    val height: Int,
    val png: String? = null,
)

@Serializable
private data class WireAdbAppLauncher(val name: String = "", val component: String = "")

@Serializable
private data class WireAdbInstalledApp(
    val name: String = "",
    @SerialName("package") val packageName: String = "",
    val launchers: List<WireAdbAppLauncher> = emptyList(),
)

@Serializable
private data class WireAdbAppsResult(val apps: List<WireAdbInstalledApp> = emptyList())

fun adbDisconnectedError(): DeviceError = DeviceError("adb_disconnected", "Android debugging disconnected.")

fun positiveAdbDimension(value: Int?): Int? = value?.takeIf { it > 0 }

fun startHelperErrorMessage(error: Exception): String =
    error.message ?: "Android debugging connection failed."

fun <T> encodeAdbRequest(
    id: String,
    owner: String,
    operation: String,
    serializer: KSerializer<T>,
    args: T,
): Result<ByteArray, DeviceError> {
    val encoded = appJson.encodeToString(
        WireAdbRequest.serializer(serializer),
        WireAdbRequest(id, owner, operation, args),
    ).toByteArray(Charsets.UTF_8)
    if (encoded.size > 1_048_576) {
        return Result.Failure(DeviceError("invalid_arguments", "Hidden request is too large."))
    }
    return Result.Success(encoded)
}

fun decodeIncomingAdbEvent(line: String): WireHelperIncomingEvent? = try {
    appJson.decodeFromString<WireHelperIncomingEvent>(line)
} catch (_: SerializationException) {
    null
}

suspend fun readHelperReadyEvent(reader: BufferedReader, ioDispatcher: CoroutineDispatcher): Result<WireHelperReadyEvent, String> {
    val ready = readHelperReadyLine(reader, ioDispatcher).getOrElse { return Result.Failure(it) }
    return parseHelperReadyEvent(ready)
}

private suspend fun readHelperReadyLine(reader: BufferedReader, ioDispatcher: CoroutineDispatcher): Result<String, String> {
    val line = readBoundedLine(reader, 1_048_576, DeviceError("adb_failed", "Android debugging response is too large."), ioDispatcher)
        .getOrElse { return Result.Failure(it.message) }
        ?: return Result.Failure("The Android debugging helper stopped.")
    return Result.Success(line)
}

private fun parseHelperReadyEvent(ready: String): Result<WireHelperReadyEvent, String> {
    val event = captureResult("Invalid helper startup message.") {
        appJson.decodeFromString<WireHelperReadyEvent>(ready)
    }.getOrElse { return Result.Failure(it) }
    if (event.event != "ready") return Result.Failure(helperReadyErrorMessage(event))
    return Result.Success(event)
}

private fun helperReadyErrorMessage(event: WireHelperReadyEvent): String =
    event.message ?: "The Android debugging helper did not start."

fun decodeAdbGeometry(source: String): Result<HiddenDisplayGeometry, DeviceError> {
    val result = captureResult({ missingGeometryFailure().error }) {
        appJson.decodeFromString<WireAdbResultEnvelope<WireDisplayGeometryResult>>(source).result
    }.getOrElse { return Result.Failure(it) } ?: return missingGeometryFailure()
    return Result.Success(HiddenDisplayGeometry(result.displayId, result.rotation, result.screenWidth, result.screenHeight))
}

private fun missingGeometryFailure(): Result.Failure<DeviceError> =
    Result.Failure(DeviceError("adb_failed", "Android did not return display geometry"))

fun decodeAdbLaunchReply(source: String): Result<HiddenDisplayLaunch, DeviceError> {
    val generation = validateHiddenLaunchEnvelope(source).getOrElse { return Result.Failure(it) }
    val geom = decodeAdbGeometry(source).getOrElse { return Result.Failure(it) }
    val taskId = captureResult({ -1 }) {
        appJson.decodeFromString<WireAdbResultEnvelope<WireLaunchTaskIdResult>>(source).result?.taskId ?: -1
    }.getOrElse { -1 }
    return Result.Success(HiddenDisplayLaunch(geom, taskId, true, generation))
}

fun decodeAdbCaptureReply(source: String): Result<HiddenCaptureResult, DeviceError> {
    val geom = decodeAdbGeometry(source).getOrElse { return Result.Failure(it) }
    val result = decodeCapturePayload(source).getOrElse { return Result.Failure(it) }
    val png = result.png ?: return Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot"))
    return Result.Success(HiddenCaptureResult(geom, result.width, result.height, png))
}

private fun decodeCapturePayload(source: String): Result<WireCaptureResult, DeviceError> =
    captureResult({ missingGeometryFailure().error }) {
        appJson.decodeFromString<WireAdbResultEnvelope<WireCaptureResult>>(source).result
    }.getOrElse { return Result.Failure(it) }?.let { Result.Success(it) } ?: missingGeometryFailure()

fun decodeAdbAppsReply(source: String): Result<List<InstalledApp>, DeviceError> =
    captureResult(::appsDecodeError) {
        val apps = appJson.decodeFromString<WireAdbResultEnvelope<WireAdbAppsResult>>(source).result?.apps ?: emptyList()
        apps.map { app ->
            InstalledApp(app.name, app.packageName, app.launchers.map { InstalledAppLauncher(it.name, it.component) })
        }
    }

private fun appsDecodeError(error: Exception): DeviceError =
    DeviceError("apps_failed", error.message ?: "Could not read installed apps.")
