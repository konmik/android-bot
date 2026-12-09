package com.zoffl.mybot.di

import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.ui.chat.DictationSessions
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.gateway.chat.ChatAttachmentStore
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.gateway.monitor.DiskMonitor
import com.zoffl.mybot.gateway.monitor.ProcessMonitor
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor

fun deviceModule() = module {
    singleOf(::AndroidAppVersion)
    singleOf(::AndroidMicrophonePermission)
    singleOf(::AndroidProviderInteraction)
    singleOf(::AdbInputLeases)
    singleOf(::AdbInputSession)
    singleOf(::AdbConnection)
    singleOf(::AndroidAdbSetup)
    singleOf(::HiddenApps)
    singleOf(::AndroidDeviceControl)
    singleOf(::DeviceOwnerPolicies)
    singleOf(::AdbAuthorizationTimeout)
    singleOf(::AdbPairing)

    singleOf(::ScreenshotFrames)
    singleOf(::DeviceAdbBackend)
    singleOf(::DeviceCommandRouter)
    singleOf(::DeviceSocketServer)
    singleOf(::ChatAttachmentStore)
    singleOf(::CameraCaptures)
    singleOf(::StoredChatImages)
    singleOf(::ProcessMonitor)
    singleOf(::DiskMonitor)
    singleOf(::DeviceSystemMonitor)
    singleOf(::DictationSessions)
}
