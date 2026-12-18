package com.zoffl.mybot.di

import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.chat.ChatImageLoader
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.mybot.gateway.device.AdbDiscovery
import com.zoffl.mybot.gateway.device.AdbIdentityStore
import com.zoffl.mybot.gateway.device.AdbInputRecoveryStore
import com.zoffl.mybot.gateway.device.AdbPairingClient
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.gateway.device.AdbSettingsStore
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.device.PreviewSurfaceGateway
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.stateful.chat.ChatAttachmentStore
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlLeases
import com.zoffl.mybot.stateful.device.VirtualScreenPreview
import com.zoffl.mybot.stateful.device.VirtualScreenSettings
import com.zoffl.mybot.stateful.speech.Dictation
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun deviceModule() = module {
    singleOf(::AndroidAppVersion)
    singleOf(::AndroidBrowserLauncher)
    singleOf(::AndroidClipboard)
    singleOf(::AdbIdentityStore)
    singleOf(::AdbDiscovery)
    singleOf(::AdbInputRecoveryStore)
    singleOf(::AdbInputLeases)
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
    singleOf(::DeviceCommandRouter)
    singleOf(::DeviceSocketServer)
    singleOf(::CameraCaptures)
    singleOf(::StoredChatImages)
    singleOf(::ChatImageLoader)
    singleOf(::ChatAttachmentStore)
    singleOf(::DeviceSystemMonitor)
    singleOf(::SpeechGateway)
    singleOf(::Dictation)
}
