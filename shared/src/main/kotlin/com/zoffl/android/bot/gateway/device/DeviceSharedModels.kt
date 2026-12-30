package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.gateway.schedule.ScheduleAccess
import kotlin.math.sqrt

enum class DisplayPolicy { PhysicalAllowed, VirtualOnly }

sealed interface IntentExtraValue {
    data object NullValue : IntentExtraValue
    data class Text(val value: String) : IntentExtraValue
    data class Flag(val value: Boolean) : IntentExtraValue
    data class IntValue(val value: Int) : IntentExtraValue
    data class LongValue(val value: Long) : IntentExtraValue
    data class DoubleValue(val value: Double) : IntentExtraValue
}

data class IntentLaunchSpec(
    val uri: String? = null, val action: String? = null, val data: String? = null, val type: String? = null,
    val packageName: String? = null, val component: String? = null,
    val categories: List<String> = emptyList(), val extras: Map<String, IntentExtraValue> = emptyMap(),
)

data class HiddenDisplayGeometry(val displayId: Int, val rotation: Int, val screenWidth: Int, val screenHeight: Int)
data class HiddenDisplayLaunch(val geometry: HiddenDisplayGeometry, val taskId: Int, val hidden: Boolean, val generation: Long)
data class HiddenCaptureResult(val geometry: HiddenDisplayGeometry, val width: Int, val height: Int, val pngBase64: String)

const val VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION = 1.0 / 8.0
val VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE: Double = sqrt(VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION)

data class InstalledAppLauncher(val name: String, val component: String)

data class InstalledApp(val name: String, val packageName: String, val launchers: List<InstalledAppLauncher>)

data class DeviceError(val code: String, val message: String, val access: ScheduleAccess? = null)
