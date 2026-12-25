package com.zoffl.android.bot.di

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.IBinder
import com.zoffl.android.bot.AdbInputMethod
import com.zoffl.android.bot.AdbInputProvider
import com.zoffl.android.bot.AdbPairingService
import com.zoffl.android.bot.AndroidComponentFactory
import com.zoffl.android.bot.MainActivity
import com.zoffl.android.bot.PreviewFrameProvider
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.SessionService
import com.zoffl.android.bot.SystemEventReceiver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.mp.KoinPlatform
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class PlainTestService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}

class PlainTestProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidComponentFactoryTest {
    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun instantiatesRegisteredComponentsFromKoinAndDelegatesOthers() {
        val app = RuntimeEnvironment.getApplication()
        startKoin {
            androidContext(app)
            modules(sharedModule(), deviceModule(), componentModule())
        }

        val factory = AndroidComponentFactory()
        val loader = javaClass.classLoader!!

        assertEquals(Application::class.java, factory.instantiateApplication(loader, Application::class.java.name).javaClass)
        assertTrue(factory.instantiateActivity(loader, MainActivity::class.java.name, Intent()) is MainActivity)
        assertEquals(Activity::class.java, factory.instantiateActivity(loader, Activity::class.java.name, null).javaClass)
        val firstSession = factory.instantiateService(loader, SessionService::class.java.name, Intent())
        val secondSession = factory.instantiateService(loader, SessionService::class.java.name, Intent())
        assertTrue(firstSession is SessionService)
        assertNotSame(firstSession, secondSession)
        assertTrue(factory.instantiateService(loader, AdbInputMethod::class.java.name, Intent()) is AdbInputMethod)
        assertTrue(factory.instantiateService(loader, AdbPairingService::class.java.name, Intent()) is AdbPairingService)
        assertTrue(factory.instantiateService(loader, ScheduleService::class.java.name, Intent()) is ScheduleService)
        assertTrue(factory.instantiateService(loader, PlainTestService::class.java.name, Intent()) is PlainTestService)
        val firstProvider = factory.instantiateProvider(loader, AdbInputProvider::class.java.name)
        val secondProvider = factory.instantiateProvider(loader, AdbInputProvider::class.java.name)
        assertTrue(firstProvider is AdbInputProvider)
        assertNotSame(firstProvider, secondProvider)
        val firstPreviewProvider = factory.instantiateProvider(loader, PreviewFrameProvider::class.java.name)
        val secondPreviewProvider = factory.instantiateProvider(loader, PreviewFrameProvider::class.java.name)
        assertTrue(firstPreviewProvider is PreviewFrameProvider)
        assertNotSame(firstPreviewProvider, secondPreviewProvider)
        assertTrue(factory.instantiateProvider(loader, PlainTestProvider::class.java.name) is PlainTestProvider)
        val firstReceiver = KoinPlatform.getKoin().get<SystemEventReceiver>()
        val secondReceiver = KoinPlatform.getKoin().get<SystemEventReceiver>()
        assertNotSame(firstReceiver, secondReceiver)
    }
}
