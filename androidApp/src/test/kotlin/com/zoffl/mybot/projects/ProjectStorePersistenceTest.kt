package com.zoffl.mybot.projects

import android.content.Context

import io.mockk.*
import android.app.Application
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.gateway.runtime.AgentStorage
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.ProjectsState

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectStorePersistenceTest {
    @Test
    fun reportsFailureWhenPreferencesCannotBeOpened() {
        val context = spyk(ContextWrapper(RuntimeEnvironment.getApplication())) {
            every { getSharedPreferences(any(), any()) } throws IOException("Storage unavailable.")
        }
        val store = ProjectStore(context, storage = AgentStorage(context))
        assertEquals("Storage unavailable.", store.save(ProjectsState()).assertFailure())
    }
}
