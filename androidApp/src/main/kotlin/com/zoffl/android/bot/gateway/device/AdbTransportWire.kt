package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import java.io.BufferedReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

enum class AdbAuthorization { Unknown, Accepted, PairingRequired }

sealed interface AdbTransportStatus {
    data class Disconnected(val generation: Long = 0, val authorization: AdbAuthorization = AdbAuthorization.Unknown) : AdbTransportStatus
    data class Connecting(val generation: Long = 0, val authorization: AdbAuthorization = AdbAuthorization.Unknown) : AdbTransportStatus
    data class Connected(val generation: Long = 0, val authorization: AdbAuthorization = AdbAuthorization.Accepted) : AdbTransportStatus
}

val AdbTransportStatus.generation: Long
    get() = when (this) {
        is AdbTransportStatus.Disconnected -> generation
        is AdbTransportStatus.Connecting -> generation
        is AdbTransportStatus.Connected -> generation
    }

val AdbTransportStatus.authorization: AdbAuthorization
    get() = when (this) {
        is AdbTransportStatus.Disconnected -> authorization
        is AdbTransportStatus.Connecting -> authorization
        is AdbTransportStatus.Connected -> authorization
    }

sealed interface AdbTransportEvent {
    data class StatusChanged(val status: AdbTransportStatus, val disconnected: Boolean = false) : AdbTransportEvent
    data class TargetTakenOver(val owner: String, val connectionGeneration: Long, val targetGeneration: Long) : AdbTransportEvent
}

sealed interface AdbPreviewEvent {
    data class Inactive(val connectionGeneration: Long) : AdbPreviewEvent
    data class Active(
        val connectionGeneration: Long,
        val width: Int,
        val height: Int,
    ) : AdbPreviewEvent
}

val AdbPreviewEvent.connectionGeneration: Long
    get() = when (this) {
        is AdbPreviewEvent.Inactive -> connectionGeneration
        is AdbPreviewEvent.Active -> connectionGeneration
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

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WireTargetArgs(@EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null)

@OptIn(ExperimentalSerializationApi::class)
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

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WirePressArgs(
    val action: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WireTypeArgs(
    val value: String,
    val inputOwner: String,
    val inputLease: String,
    val inputDeadline: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WireEditorActionArgs(
    val inputOwner: String,
    val inputLease: String,
    val inputDeadline: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetGeneration: Long? = null,
)

@OptIn(ExperimentalSerializationApi::class)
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
    val displayId: Int? = null,
    val rotation: Int? = null,
    val screenWidth: Int? = null,
    val screenHeight: Int? = null,
)

@Serializable
private data class WireLaunchTaskIdResult(val taskId: Int? = null)

@Serializable
private data class WireCaptureResult(
    val width: Int? = null,
    val height: Int? = null,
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

fun nonEmptyAdbQuery(query: String): String? = if (query.isNotEmpty()) query else null

fun isAdbGenerationMismatch(expectedGeneration: Long?, currentGeneration: Long): Boolean =
    expectedGeneration != null && expectedGeneration != currentGeneration

fun positiveAdbDimension(value: Int?): Int? {
    if (value == null) return null
    return positiveAdbIntOrNull(value)
}

private fun positiveAdbIntOrNull(value: Int): Int? =
    if (value > 0) value else null

suspend fun mapStartHelperFailure(error: Exception): Result<Unit, String> =
    if (error is CancellationException) mapCancelledStartFailure(error)
    else Result.Failure(startHelperErrorMessage(error))

private suspend fun mapCancelledStartFailure(error: CancellationException): Result<Unit, String> {
    currentCoroutineContext().ensureActive()
    return Result.Failure(cancelledStartMessage(error))
}

private fun cancelledStartMessage(error: CancellationException): String =
    if (error is TimeoutCancellationException) "Android debugging connection timed out."
    else "Android debugging setup was cancelled."

private fun startHelperErrorMessage(error: Exception): String =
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
    val event = appJson.decodeFromString<WireHelperReadyEvent>(ready)
    if (event.event != "ready") return Result.Failure(helperReadyErrorMessage(event))
    return Result.Success(event)
}

private fun helperReadyErrorMessage(event: WireHelperReadyEvent): String =
    event.message ?: "The Android debugging helper did not start."

fun decodeAdbGeometry(source: String): Result<HiddenDisplayGeometry, DeviceError> {
    val result = decodeGeometryPayload(source).getOrElse { return Result.Failure(it) }
        ?: return missingGeometryFailure()
    return buildDisplayGeometry(result)
}

private fun decodeGeometryPayload(source: String): Result<WireDisplayGeometryResult?, DeviceError> =
    captureResult({ missingGeometryFailure().error }) {
        appJson.decodeFromString<WireAdbResultEnvelope<WireDisplayGeometryResult>>(source).result
    }

private fun buildDisplayGeometry(result: WireDisplayGeometryResult): Result<HiddenDisplayGeometry, DeviceError> {
    val displayId = result.displayId ?: return missingGeometryFailure()
    return buildDisplayGeometryWithId(displayId, result)
}

private fun buildDisplayGeometryWithId(
    displayId: Int,
    result: WireDisplayGeometryResult,
): Result<HiddenDisplayGeometry, DeviceError> {
    val rotation = result.rotation ?: return missingGeometryFailure()
    return buildDisplayGeometryWithRotation(displayId, rotation, result)
}

private fun buildDisplayGeometryWithRotation(
    displayId: Int,
    rotation: Int,
    result: WireDisplayGeometryResult,
): Result<HiddenDisplayGeometry, DeviceError> {
    val width = result.screenWidth ?: return missingGeometryFailure()
    return buildDisplayGeometryWithWidth(displayId, rotation, width, result)
}

private fun buildDisplayGeometryWithWidth(
    displayId: Int,
    rotation: Int,
    width: Int,
    result: WireDisplayGeometryResult,
): Result<HiddenDisplayGeometry, DeviceError> {
    val height = result.screenHeight ?: return missingGeometryFailure()
    return Result.Success(HiddenDisplayGeometry(displayId, rotation, width, height))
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
    return buildCaptureResult(geom, result)
}

private fun decodeCapturePayload(source: String): Result<WireCaptureResult, DeviceError> {
    val payload = captureResult({ missingGeometryFailure().error }) {
        appJson.decodeFromString<WireAdbResultEnvelope<WireCaptureResult>>(source).result
    }.getOrElse { return Result.Failure(it) }
    return if (payload != null) Result.Success(payload) else missingGeometryFailure()
}

private fun buildCaptureResult(
    geom: HiddenDisplayGeometry,
    result: WireCaptureResult,
): Result<HiddenCaptureResult, DeviceError> {
    val width = result.width ?: return missingGeometryFailure()
    return buildCaptureResultWithWidth(geom, width, result)
}

private fun buildCaptureResultWithWidth(
    geom: HiddenDisplayGeometry,
    width: Int,
    result: WireCaptureResult,
): Result<HiddenCaptureResult, DeviceError> {
    val height = result.height ?: return missingGeometryFailure()
    return buildCaptureResultWithSize(geom, width, height, result)
}

private fun buildCaptureResultWithSize(
    geom: HiddenDisplayGeometry,
    width: Int,
    height: Int,
    result: WireCaptureResult,
): Result<HiddenCaptureResult, DeviceError> {
    val png = result.png ?: return Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot"))
    return Result.Success(HiddenCaptureResult(geom, width, height, png))
}

fun decodeAdbAppsReply(source: String): Result<List<InstalledApp>, DeviceError> =
    captureResult(::appsDecodeError) {
        mapWireAppsResult(appJson.decodeFromString<WireAdbResultEnvelope<WireAdbAppsResult>>(source).result)
    }

private fun appsDecodeError(error: Exception): DeviceError =
    DeviceError("apps_failed", error.message ?: "Could not read installed apps.")

private fun mapWireAppsResult(result: WireAdbAppsResult?): List<InstalledApp> {
    if (result == null) return emptyList()
    return mapInstalledApps(result.apps)
}

private fun mapInstalledApps(apps: List<WireAdbInstalledApp>): List<InstalledApp> =
    apps.map(::toInstalledApp)

private fun toInstalledApp(app: WireAdbInstalledApp): InstalledApp =
    InstalledApp(app.name, app.packageName, app.launchers.map(::toInstalledAppLauncher))

private fun toInstalledAppLauncher(launcher: WireAdbAppLauncher): InstalledAppLauncher =
    InstalledAppLauncher(launcher.name, launcher.component)
