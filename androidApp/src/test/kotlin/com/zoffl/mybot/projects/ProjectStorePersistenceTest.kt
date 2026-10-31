package com.zoffl.mybot.projects

import android.app.Application
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.runtime.AgentStorage
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectStorePersistenceTest {
    @Test
    fun reportsFailureWhenPreferencesCannotBeOpened() {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = throw IOException("Storage unavailable.")
        }
        val store = ProjectStore(context, storage = AgentStorage(context.filesDir))
        assertEquals("Storage unavailable.", store.save(ProjectsState()).assertFailure())
    }
}
