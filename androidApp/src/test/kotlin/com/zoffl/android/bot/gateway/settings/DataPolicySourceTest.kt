package com.zoffl.android.bot.gateway.settings

import android.app.Application
import android.content.Context
import android.content.res.AssetManager
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.util.Result
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DataPolicySourceTest {
    @Test
    fun loadsBundledDataPolicyAssetWithExpandedPlaceholdersAndAllCategories() = runTest {
        val source = DataPolicySource(RuntimeEnvironment.getApplication(), mockDispatchers())
        val result = source.load()
        val document = assertIs<Result.Success<DataPolicyDocument>>(result).value

        assertEquals("zoffl.com", document.developer)
        assertEquals("support@zoffl.com", document.contact)
        assertEquals("2026-12-26", document.effectiveDate)
        assertEquals(3, document.shortVersion.size)
        assertTrue(document.shortVersion.all { it.isNotBlank() })
        assertEquals(
            listOf("stays", "leaves", "control", "security", "deletion", "contact"),
            document.sections.map { it.id },
        )
        assertEquals(DataPolicyCategory.entries.toSet(), document.sections.map { it.category }.toSet())
        assertTrue(document.sections.all { it.title.isNotBlank() && it.badge.isNotBlank() && it.items.isNotEmpty() })

        val allTexts = document.shortVersion + document.sections.flatMap { section -> section.items.map { it.text } }
        assertFalse(allTexts.any { it.contains("{{APP_NAME}}") || it.contains("{{PACKAGE_NAME}}") })

        val leavesSection = document.sections.first { it.id == "leaves" }
        assertTrue(leavesSection.items.any { it.label == "Firebase Analytics (Google)" })
        assertTrue(leavesSection.items.any { it.label == "Firebase Crashlytics (Google)" })

        val contactSection = document.sections.first { it.id == "contact" }
        assertTrue(
            contactSection.items.any {
                it.label == "App and package" && it.text == "${BuildConfig.APP_NAME}, package ${BuildConfig.APPLICATION_ID}."
            },
        )
    }

    @Test
    fun returnsFailureWhenAssetCannotBeRead() = runTest {
        val assets = mockk<AssetManager> {
            every { open("data_policy.json") } throws IOException("missing asset")
        }
        val context = mockk<Context> {
            every { this@mockk.assets } returns assets
            every { getString(any()) } answers { RuntimeEnvironment.getApplication().getString(firstArg()) }
        }
        val source = DataPolicySource(context, mockDispatchers())
        val failure = assertIs<Result.Failure<String>>(source.load())
        assertEquals("Could not load the data policy.", failure.error)
    }

    @Test
    fun returnsFailureWhenAssetContainsInvalidJson() = runTest {
        val assets = mockk<AssetManager> {
            every { open("data_policy.json") } returns ByteArrayInputStream("{invalid".toByteArray())
        }
        val context = mockk<Context> {
            every { this@mockk.assets } returns assets
            every { getString(any()) } answers { RuntimeEnvironment.getApplication().getString(firstArg()) }
        }
        val source = DataPolicySource(context, mockDispatchers())
        val failure = assertIs<Result.Failure<String>>(source.load())
        assertEquals("Could not load the data policy.", failure.error)
    }
}
