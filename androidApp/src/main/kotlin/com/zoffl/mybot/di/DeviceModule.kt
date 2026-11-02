package com.zoffl.mybot.di

import android.app.Application
import android.content.Context
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbSetup
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.device.HiddenAppConnection
import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies
import com.zoffl.mybot.stateful.device.AdbPairingState
import android.speech.SpeechRecognizer
import com.zoffl.mybot.gateway.chat.ChatAttachmentStore
import com.zoffl.mybot.gateway.chat.ChatImagePreviews
import com.zoffl.mybot.gateway.chat.ChatImages
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.gateway.monitor.DiskMonitor
import com.zoffl.mybot.gateway.monitor.ProcessMonitor
import com.zoffl.mybot.gateway.speech.AndroidDictationRecognizer
import com.zoffl.mybot.ui.chat.DictationSession
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.module.dsl.factoryOf
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.gateway.monitor.SystemMonitor
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor

fun deviceModule() = module {
    singleOf(::AdbInputLeases)
    singleOf(::AdbInputSession)
    singleOf(::AdbConnection)
    singleOf(::createHiddenAppConnection)
    singleOf(::AdbSetup)
    singleOf(::HiddenApps)
    singleOf(::DeviceControl)
    singleOf(::DeviceOwnerPolicies)
    singleOf(::AdbPairingState)

    factoryOf(::ScreenshotFrames)
    singleOf(::DeviceAdbBackend)
    singleOf(::DeviceCommandRouter)
    singleOf(::ChatAttachmentStore)
    singleOf(::ChatImagePreviews)
    singleOf(::ChatImages)
    singleOf(::createProcessMonitor)
    singleOf(::createDiskMonitor)
    singleOf(::createSystemMonitor)
    factoryOf(::createDictationSession)
}

private fun createProcessMonitor(ioDispatcher: CoroutineDispatcher) = ProcessMonitor(ioDispatcher = ioDispatcher)

private fun createDiskMonitor(app: Application, ioDispatcher: CoroutineDispatcher) =
    DiskMonitor(app.dataDir, listOf(File(app.applicationInfo.sourceDir)) +
        app.applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(app.applicationInfo.nativeLibraryDir), ioDispatcher)

private fun createSystemMonitor(process: ProcessMonitor, disk: DiskMonitor): SystemMonitor =
    DeviceSystemMonitor(process, disk)

private fun createHiddenAppConnection(connection: AdbConnection): HiddenAppConnection = connection

private fun createDictationSession(context: Context): DictationSession {
    val applicationContext = context.applicationContext
    return DictationSession(
        available = { SpeechRecognizer.isOnDeviceRecognitionAvailable(applicationContext) },
        createRecognizer = { AndroidDictationRecognizer(applicationContext) },
    )
}
