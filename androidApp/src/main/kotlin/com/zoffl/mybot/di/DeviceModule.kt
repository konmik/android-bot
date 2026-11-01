package com.zoffl.mybot.di

import android.app.Application
import com.zoffl.mybot.device.AdbInputLeases
import com.zoffl.mybot.device.AdbInputSession
import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.device.HiddenAppConnection
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.DeviceOwnerPolicies
import com.zoffl.mybot.ui.adb.AdbPairingState
import android.speech.SpeechRecognizer
import com.zoffl.mybot.chat.ChatAttachmentStore
import com.zoffl.mybot.chat.ChatImagePreviews
import com.zoffl.mybot.chat.ChatImages
import com.zoffl.mybot.device.DeviceCommandRouter
import com.zoffl.mybot.device.DeviceAdbBackend
import com.zoffl.mybot.device.ScreenshotFrames
import com.zoffl.mybot.monitor.DiskMonitor
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.ui.chat.AndroidDictationRecognizer
import com.zoffl.mybot.ui.chat.DictationCallbacks
import com.zoffl.mybot.ui.chat.DictationSession
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.module.dsl.factoryOf
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.monitor.SystemMonitor
import com.zoffl.mybot.monitor.DeviceSystemMonitor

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
    factory { (callbacks: DictationCallbacks) ->
        DictationSession(
            available = { SpeechRecognizer.isOnDeviceRecognitionAvailable(callbacks.context) },
            createRecognizer = { AndroidDictationRecognizer(callbacks.context) },
            onTranscript = callbacks.onTranscript,
            onBusy = callbacks.onBusy,
            onError = callbacks.onError,
        )
    }
}

private fun createProcessMonitor(ioDispatcher: CoroutineDispatcher) = ProcessMonitor(ioDispatcher = ioDispatcher)

private fun createDiskMonitor(app: Application, ioDispatcher: CoroutineDispatcher) =
    DiskMonitor(app.dataDir, listOf(File(app.applicationInfo.sourceDir)) +
        app.applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(app.applicationInfo.nativeLibraryDir), ioDispatcher)

private fun createSystemMonitor(process: ProcessMonitor, disk: DiskMonitor): SystemMonitor =
    DeviceSystemMonitor(process, disk)

private fun createHiddenAppConnection(connection: AdbConnection): HiddenAppConnection = connection
