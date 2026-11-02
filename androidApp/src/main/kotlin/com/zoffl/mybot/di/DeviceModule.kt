package com.zoffl.mybot.di

import com.zoffl.mybot.gateway.chat.CachedChatImagePreviews
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.speech.MicrophonePermission
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.gateway.settings.ProviderInteraction
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.ui.chat.DictationSessions
import com.zoffl.mybot.gateway.monitor.AppVersion
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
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
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import com.zoffl.mybot.gateway.monitor.SystemMonitor
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor

fun deviceModule() = module {
    singleOf(::createAppVersion)
    singleOf(::createMicrophonePermission)
    singleOf(::createProviderInteraction)
    singleOf(::AdbInputLeases)
    singleOf(::AdbInputSession)
    singleOf(::AdbConnection)
    singleOf(::createHiddenAppConnection)
    singleOf(::createAdbSetup)
    singleOf(::HiddenApps)
    singleOf(::createDeviceControl)
    singleOf(::DeviceOwnerPolicies)
    singleOf(::AdbPairingState)

    singleOf(::ScreenshotFrames)
    singleOf(::DeviceAdbBackend)
    singleOf(::DeviceCommandRouter)
    singleOf(::ChatAttachmentStore)
    singleOf(::createChatImagePreviews)
    singleOf(::createChatImages)
    singleOf(::createProcessMonitor)
    singleOf(::createDiskMonitor)
    singleOf(::createSystemMonitor)
    singleOf(::createDictationSessions)
}

private fun createProcessMonitor(ioDispatcher: CoroutineDispatcher) = ProcessMonitor(ioDispatcher = ioDispatcher)

private fun createDiskMonitor(app: Application, ioDispatcher: CoroutineDispatcher) =
    DiskMonitor(app.dataDir, listOf(File(app.applicationInfo.sourceDir)) +
        app.applicationInfo.splitSourceDirs.orEmpty().map(::File) + File(app.applicationInfo.nativeLibraryDir), ioDispatcher)

private fun createSystemMonitor(process: ProcessMonitor, disk: DiskMonitor): SystemMonitor =
    DeviceSystemMonitor(process, disk)

private fun createHiddenAppConnection(connection: AdbConnection): HiddenAppConnection = connection

private fun createDictationSessions(context: Context) = DictationSessions {
    val applicationContext = context.applicationContext
    DictationSession(
        available = { SpeechRecognizer.isOnDeviceRecognitionAvailable(applicationContext) },
        createRecognizer = { AndroidDictationRecognizer(applicationContext) },
    )
}

private fun createAdbSetup(connection: AdbConnection, dispatcher: CoroutineDispatcher): AdbSetup = AndroidAdbSetup(connection, dispatcher)

private fun createDeviceControl(connection: AdbConnection, setup: AdbSetup, hiddenApps: HiddenApps, policies: DeviceOwnerPolicies, dispatcher: CoroutineDispatcher): DeviceControl =
    AndroidDeviceControl(connection, setup, hiddenApps, policies, dispatcher)

private fun createChatImages(context: Context, store: ChatAttachmentStore, dispatcher: CoroutineDispatcher): ChatImages = StoredChatImages(context, store, dispatcher)

private fun createChatImagePreviews(store: ChatAttachmentStore, dispatcher: CoroutineDispatcher): ChatImagePreviews = CachedChatImagePreviews(store, dispatcher)

private fun createMicrophonePermission(context: Context): MicrophonePermission = AndroidMicrophonePermission(context)

private fun createProviderInteraction(context: Context): ProviderInteraction = AndroidProviderInteraction(context)

private fun createAppVersion(app: Application): AppVersion = AndroidAppVersion(app)
