package com.zoffl.android.bot.di

import com.zoffl.android.bot.gateway.chat.CameraCaptures
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import com.zoffl.android.bot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbIdentityStore
import com.zoffl.android.bot.gateway.device.AdbInputGateway
import com.zoffl.android.bot.gateway.device.AdbInputRecoveryStore
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.gateway.device.AdbPairingLauncher
import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.gateway.device.ScreenshotFrames
import com.zoffl.android.bot.gateway.links.AndroidLinkLauncher
import com.zoffl.android.bot.gateway.monitor.AndroidAppVersion
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.handler.device.ScheduleCommandHandler
import com.zoffl.android.bot.stateful.SessionNotificationTracker
import com.zoffl.android.bot.stateful.chat.ChatAttachmentStore
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.AdbPairing
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.speech.Dictation
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun deviceModule() = module {
    singleOf(::AndroidAppVersion)
    singleOf(::AndroidLinkLauncher)
    singleOf(::AndroidClipboard)
    singleOf(::AdbIdentityStore)
    singleOf(::AdbDiscovery)
    singleOf(::AdbInputRecoveryStore)
    singleOf(::AdbInputGateway)
    singleOf(::AdbInputSession)
    singleOf(::AdbTransport)
    singleOf(::AdbConnection)
    singleOf(::PreviewSurfaceGateway)
    singleOf(::VirtualScreenPreview)
    singleOf(::VirtualScreenSettings)
    singleOf(::AdbSettingsStore)
    singleOf(::AdbPairingClient)
    singleOf(::AndroidAdbSetup)
    singleOf(::HiddenApps)
    singleOf(::DeviceControlLeases)
    singleOf(::AndroidDeviceControl)
    singleOf(::AdbAuthorizationTimeoutSetting)
    singleOf(::AdbAuthorizationTimeout)
    singleOf(::AdbPairing)
    singleOf(::AdbPairingLauncher)
    singleOf(::ScreenshotFrames)
    singleOf(::DeviceAdbBackend)
    singleOf(::DeviceSocketGateway)
    singleOf(::ScheduleCommandHandler)
    singleOf(::DeviceCommandHandler)
    singleOf(::SessionNotificationTracker)
    singleOf(::CameraCaptures)
    singleOf(::StoredChatImages)
    singleOf(::ChatImageLoader)
    singleOf(::ChatAttachmentStore)
    singleOf(::DeviceSystemMonitor)
    singleOf(::SpeechGateway)
    singleOf(::Dictation)
}
