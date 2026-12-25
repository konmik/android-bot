package com.zoffl.android.bot.storage

import com.zoffl.android.bot.util.commitChanges

import io.mockk.every
import io.mockk.mockk
import android.content.SharedPreferences
import android.app.Application
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PreferencesTest {
    private val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("preferences-test", 0)

    @Test
    fun commitsAllChangesTogetherAndCanClearThem() {
        preferences.commitChanges("Save failed.") {
            putString("previous", "keyboard")
            putInt("task", 42)
        }.assertSuccess()
        assertEquals("keyboard", preferences.getString("previous", null))
        assertEquals(42, preferences.getInt("task", -1))
        preferences.commitChanges("Clear failed.") { clear() }.assertSuccess()
        assertFalse(preferences.contains("previous"))
        assertFalse(preferences.contains("task"))
    }

    @Test
    fun reportsRejectedCommitsWithoutUsingApply() {
        var commits = 0
        val editor = mockk<SharedPreferences.Editor> {
            every { putString("key", "value") } returns this@mockk
            every { commit() } answers { commits++; false }
            every { apply() } throws AssertionError("Writes must report persistence failures.")
        }
        val failing = mockk<SharedPreferences> { every { edit() } returns editor }
        assertEquals("Save failed.", failing.commitChanges("Save failed.") { putString("key", "value") }.assertFailure())
        assertEquals(1, commits)
    }

    @Test
    fun reportsEditorFailuresAndPreservesCancellation() {
        val failing = mockk<SharedPreferences> { every { edit() } throws IOException("Storage unavailable.") }
        assertEquals("Storage unavailable.", failing.commitChanges("Save failed.") { clear() }.assertFailure())
        assertEquals("Save failed.", preferences.commitChanges("Save failed.") { throw IOException() }.assertFailure())
        val cancelled = CancellationException("Cancelled")
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            preferences.commitChanges("Save failed.") { throw cancelled }.assertSuccess()
        })
    }
}
