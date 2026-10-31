package com.zoffl.mybot.ui

import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.readiness.SetupReadiness
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialDraft
import com.zoffl.mybot.search.SearchPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SetupReadinessTest {
    private val ready = SetupReadiness(
        Readiness.Ready(ProviderCatalog()), Readiness.Ready(DeviceControlState(connected = true)),
        Readiness.Ready(CredentialKind.None), Readiness.Ready(SearchPreferences(loaded = true, defaultEngine = "fixture")),
    )

    @Test
    fun everyPrerequisiteIsRequired() {
        assertEquals(true, ready.ready)
        for (unavailable in listOf(Readiness.Loading, Readiness.NotSetUp)) {
            for (state in listOf(ready.copy(model = unavailable), ready.copy(deviceControl = unavailable),
                ready.copy(credential = unavailable), ready.copy(search = unavailable))) {
                assertFalse(state.ready)
                assertEquals(unavailable == Readiness.Loading, state.loading)
            }
        }
    }

    @Test
    fun searchMustFinishLoadingAndHaveADefault() {
        for (search in listOf(SearchPreferences(), SearchPreferences(loaded = true), SearchPreferences(defaultEngine = "fixture"))) {
            assertFalse(ready.copy(search = search.readiness).ready)
        }
    }

    @Test
    fun credentialDraftNeverPrintsSecret() {
        val secret = "Private % 42"
        val draft = ScreenCredentialDraft(CredentialKind.Password, secret.toCharArray())
        assertFalse(draft.toString().contains(secret))
        draft.close()
        assertFalse(draft.toString().contains(secret))
    }
}
