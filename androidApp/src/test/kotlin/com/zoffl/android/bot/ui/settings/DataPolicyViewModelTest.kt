package com.zoffl.android.bot.ui.settings

import android.content.res.Resources
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.DataPolicyCategory
import com.zoffl.android.bot.gateway.settings.DataPolicyDocument
import com.zoffl.android.bot.gateway.settings.DataPolicyEntry
import com.zoffl.android.bot.gateway.settings.DataPolicySection
import com.zoffl.android.bot.gateway.settings.DataPolicySource
import com.zoffl.android.bot.ui.settings.datapolicy.DataPolicyUiState
import com.zoffl.android.bot.ui.settings.datapolicy.DataPolicyViewModel
import com.zoffl.android.bot.ui.settings.datapolicy.filterPolicySections
import com.zoffl.android.bot.ui.settings.datapolicy.formatPlainTextPolicy
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DataPolicyViewModelTest {
    private val sampleDocument = DataPolicyDocument(
        developer = "[Your Name or Company]",
        contact = "[your-privacy-email@example.com]",
        effectiveDate = "[YYYY-MM-DD]",
        shortVersion = listOf(
            "We run no developer servers.",
            "Data leaves only for configured services.",
        ),
        sections = listOf(
            DataPolicySection(
                id = "stays",
                category = DataPolicyCategory.Local,
                badge = "On device",
                title = "What stays on your phone",
                items = listOf(DataPolicyEntry("App storage data", "Chats stay in app storage.")),
            ),
            DataPolicySection(
                id = "leaves",
                category = DataPolicyCategory.External,
                badge = "Leaves phone",
                title = "What leaves your phone",
                items = listOf(DataPolicyEntry("AI providers", "Prompts go over HTTPS.")),
            ),
            DataPolicySection(
                id = "control",
                category = DataPolicyCategory.External,
                badge = "Local ADB",
                title = "Device control and permissions",
                items = listOf(DataPolicyEntry("Local Android debugging", "Uses local debugging.")),
            ),
            DataPolicySection(
                id = "security",
                category = DataPolicyCategory.Security,
                badge = "Security",
                title = "Security",
                items = listOf(DataPolicyEntry("Network transport", "Built-in providers use HTTPS.")),
            ),
            DataPolicySection(
                id = "deletion",
                category = DataPolicyCategory.Security,
                badge = "Deletion",
                title = "Retention and deletion",
                items = listOf(DataPolicyEntry("Zero developer storage", "We keep no data.")),
            ),
            DataPolicySection(
                id = "contact",
                category = DataPolicyCategory.Contact,
                badge = "Developer",
                title = "Changes and contact",
                items = listOf(DataPolicyEntry("Privacy contact", "Email [your-privacy-email@example.com].")),
            ),
        ),
    )

    private val resources = mockk<Resources> {
        every { getString(R.string.data_policy_plain_heading, any()) } answers {
            "Data policy for ${secondArg<Array<Any>>().first()}"
        }
        every { getString(R.string.data_policy_plain_package, any()) } answers {
            "Package: ${secondArg<Array<Any>>().first()}"
        }
        every { getString(R.string.data_policy_plain_developer, any()) } answers {
            "Developer: ${secondArg<Array<Any>>().first()}"
        }
        every { getString(R.string.data_policy_plain_contact, any()) } answers {
            "Contact: ${secondArg<Array<Any>>().first()}"
        }
        every { getString(R.string.data_policy_plain_effective_date, any()) } answers {
            "Effective date: ${secondArg<Array<Any>>().first()}"
        }
        every { getString(R.string.data_policy_plain_short_version) } returns "THE SHORT VERSION"
    }

    private fun testWithMain(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            action(store)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun loadsDocumentFromLoadingToLoaded() = testWithMain { store ->
        val pending = CompletableDeferred<Result<DataPolicyDocument, String>>()
        val source = mockk<DataPolicySource> {
            coEvery { load() } coAnswers { pending.await() }
        }
        val clipboard = mockk<AndroidClipboard>()
        val model = DataPolicyViewModel(source, clipboard)
        store.put("data-policy", model)
        runCurrent()
        assertIs<DataPolicyUiState.Loading>(model.state.value)
        pending.complete(Result.Success(sampleDocument))
        runCurrent()
        val loaded = assertIs<DataPolicyUiState.Loaded>(model.state.value)
        assertEquals(sampleDocument, loaded.document)
        coVerify(exactly = 1) { source.load() }
    }

    @Test
    fun reportsFailureWhenDocumentCannotBeLoaded() = testWithMain { store ->
        val source = mockk<DataPolicySource> {
            coEvery { load() } returns Result.Failure("Could not load the data policy.")
        }
        val clipboard = mockk<AndroidClipboard>()
        val model = DataPolicyViewModel(source, clipboard)
        store.put("data-policy", model)
        runCurrent()
        val failed = assertIs<DataPolicyUiState.Failed>(model.state.value)
        assertEquals("Could not load the data policy.", failed.message)
    }

    @Test
    fun copyToClipboardDelegatesToClipboardGateway() = testWithMain { store ->
        val source = mockk<DataPolicySource> {
            coEvery { load() } returns Result.Success(sampleDocument)
        }
        val clipboard = mockk<AndroidClipboard> {
            coEvery { copy("policy text") } returns Result.Success(Unit)
            coEvery { copy("bad") } returns Result.Failure("Could not copy to the clipboard.")
        }
        val model = DataPolicyViewModel(source, clipboard)
        store.put("data-policy", model)
        runCurrent()
        assertEquals(Result.Success(Unit), model.copyToClipboard("policy text"))
        assertEquals(Result.Failure("Could not copy to the clipboard."), model.copyToClipboard("bad"))
        coVerify(exactly = 1) { clipboard.copy("policy text") }
        coVerify(exactly = 1) { clipboard.copy("bad") }
    }

    @Test
    fun filtersSectionsByEveryCategory() {
        assertEquals(
            listOf("stays", "leaves", "control", "security", "deletion", "contact"),
            filterPolicySections(sampleDocument, null).map { it.id },
        )
        assertEquals(
            listOf("stays"),
            filterPolicySections(sampleDocument, DataPolicyCategory.Local).map { it.id },
        )
        assertEquals(
            listOf("leaves", "control"),
            filterPolicySections(sampleDocument, DataPolicyCategory.External).map { it.id },
        )
        assertEquals(
            listOf("security", "deletion"),
            filterPolicySections(sampleDocument, DataPolicyCategory.Security).map { it.id },
        )
        assertEquals(
            listOf("contact"),
            filterPolicySections(sampleDocument, DataPolicyCategory.Contact).map { it.id },
        )
    }

    @Test
    fun formatsPlainTextPolicyWithMetadataSummaryAndSections() {
        val formatted = formatPlainTextPolicy(sampleDocument, resources)
        assertTrue(formatted.contains("Data policy for ${BuildConfig.APP_NAME}"))
        assertTrue(formatted.contains("Package: ${BuildConfig.APPLICATION_ID}"))
        assertTrue(formatted.contains("Developer: [Your Name or Company]"))
        assertTrue(formatted.contains("Contact: [your-privacy-email@example.com]"))
        assertTrue(formatted.contains("Effective date: [YYYY-MM-DD]"))
        assertTrue(formatted.contains("THE SHORT VERSION"))
        assertTrue(formatted.contains("We run no developer servers."))
        assertTrue(formatted.contains("WHAT STAYS ON YOUR PHONE"))
        assertTrue(formatted.contains("- App storage data: Chats stay in app storage."))
        assertTrue(formatted.contains("WHAT LEAVES YOUR PHONE"))
        assertTrue(formatted.contains("- AI providers: Prompts go over HTTPS."))
        assertTrue(formatted.contains("CHANGES AND CONTACT"))
        assertTrue(formatted.contains("- Privacy contact: Email [your-privacy-email@example.com]."))
    }
}
