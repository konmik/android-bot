package com.zoffl.mybot.di

import com.zoffl.mybot.gateway.chat.CachedChatImagePreviews
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.ui.chat.DictationSessions
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import android.app.Application
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies
import com.zoffl.mybot.stateful.device.AdbPairingState
import com.zoffl.mybot.gateway.chat.ChatAttachmentStore
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.gateway.monitor.DiskMonitor
import com.zoffl.mybot.gateway.monitor.ProcessMonitor
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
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
    singleOf(::AdbPairingState)

    singleOf(::ScreenshotFrames)
    singleOf(::DeviceAdbBackend)
    singleOf(::DeviceCommandRouter)
    singleOf(::ChatAttachmentStore)
    singleOf(::CachedChatImagePreviews)
    singleOf(::StoredChatImages)
    singleOf(::createProcessMonitor)
    singleOf(::createDiskMonitor)
    singleOf(::DeviceSystemMonitor)
    singleOf(::DictationSessions)
}

private fun createProcessMonitor(ioDispatcher: CoroutineDispatcher) = ProcessMonitor(ioDispatcher = ioDispatcher)

private fun createDiskMonitor(app: Application, ioDispatcher: CoroutineDispatcher) =
    DiskMonitor(app.dataDir, listOf(File(app.applicationInfo.sourceDir)) +
        app.applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(app.applicationInfo.nativeLibraryDir), ioDispatcher)
