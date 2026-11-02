package com.zoffl.mybot.ui

import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.readiness.SetupReady
import com.zoffl.mybot.readiness.SetupPartial
import com.zoffl.mybot.readiness.setupReadiness
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchSettings
import kotlin.test.assertIs
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.search.SearchPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SetupReadinessTest {
    @Test
    fun everyComponentMustBeReadyBeforeSetupDataIsAvailable() {
        val provider = readyProvider()
        val device = Readiness.Ready(DeviceControlState())
        val credential = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
        val search = readySearch()
        val ready = setupReadiness(provider, device, credential, search)
        assertIs<SetupReady>(ready)
        for (unavailable in listOf(Readiness.Loading, Readiness.NotSetUp)) {
            assertIs<SetupPartial>(setupReadiness(unavailable, device, credential, search))
            assertIs<SetupPartial>(setupReadiness(provider, unavailable, credential, search))
            assertIs<SetupPartial>(setupReadiness(provider, device, unavailable, search))
            assertIs<SetupPartial>(setupReadiness(provider, device, credential, unavailable))
        }
        assertIs<SetupPartial>(setupReadiness(provider, device, credential,
            Readiness.Partial(SearchSetupState(SearchSettings()))))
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
