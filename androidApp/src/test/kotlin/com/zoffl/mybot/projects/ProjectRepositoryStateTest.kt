package com.zoffl.mybot.projects

import android.app.Application
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.ProjectRepository

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectRepositoryStateTest {
    @Test
    fun identityPublicationMatchesStorageWhenSavingProjectsFails() {
        val app = RuntimeEnvironment.getApplication()
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val preferences = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by preferences {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = preferences.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                                editor.putString(key, value)
                                return this
                            }
                            override fun commit(): Boolean = false
                        }
                    }
                }
            }
        }
        val storage = AgentStorage(app.filesDir)
        val identity = ChatIdentityStore(app)
        val repository = ProjectRepository(ProjectStore(context, storage = storage), identity, storage)
        val before = repository.state.value
        assertEquals("Could not save projects.", repository.clearSession().assertFailure())
        val published = repository.state.value.chatSessionId.assertSuccess()
        assertNotEquals(before.chatSessionId.assertSuccess(), published)
        assertEquals(identity.current().assertSuccess(), published)
        assertEquals(published, repository.forDirectory("/workspace").assertSuccess().id)
        assertEquals(before.projects, repository.state.value.projects)
    }
}
