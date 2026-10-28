package com.zoffl.mybot.di

import android.app.Application
import android.content.Context
import android.speech.SpeechRecognizer
import com.zoffl.mybot.chat.ChatAttachmentStore
import com.zoffl.mybot.chat.ChatImagePreviews
import com.zoffl.mybot.chat.ChatImages
import com.zoffl.mybot.device.DeviceAdbBackend
import com.zoffl.mybot.device.ScreenshotFrames
import com.zoffl.mybot.monitor.DiskMonitor
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.ui.chat.AndroidDictationRecognizer
import com.zoffl.mybot.ui.chat.DictationCallbacks
import com.zoffl.mybot.ui.chat.DictationRecognizer
import com.zoffl.mybot.ui.chat.DictationSession
import java.io.File
import org.koin.core.module.dsl.factoryOf
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import org.koin.core.parameter.parametersOf

fun deviceModule() = module {
    factoryOf(::ScreenshotFrames)
    singleOf(::DeviceAdbBackend)
    singleOf(::ChatAttachmentStore)
    singleOf(::ChatImagePreviews)
    singleOf(::ChatImages)
    singleOf(::createProcessMonitor)
    singleOf(::createDiskMonitor)
    singleOf(::createSystemMonitor)
    factory<DictationRecognizer> { (context: Context) -> AndroidDictationRecognizer(context) }
    factory { (callbacks: DictationCallbacks) ->
        DictationSession(
            available = { SpeechRecognizer.isOnDeviceRecognitionAvailable(callbacks.context) },
            createRecognizer = { get<DictationRecognizer> { parametersOf(callbacks.context) } },
            onTranscript = callbacks.onTranscript,
            onBusy = callbacks.onBusy,
            onError = callbacks.onError,
        )
    }
}

private fun createProcessMonitor() = ProcessMonitor()

private fun createDiskMonitor(app: Application) =
    DiskMonitor(app.dataDir, listOf(File(app.applicationInfo.sourceDir)) +
        app.applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(app.applicationInfo.nativeLibraryDir))

private fun createSystemMonitor(process: ProcessMonitor, disk: DiskMonitor): com.zoffl.mybot.monitor.SystemMonitor =
    com.zoffl.mybot.monitor.DeviceSystemMonitor(process, disk)
