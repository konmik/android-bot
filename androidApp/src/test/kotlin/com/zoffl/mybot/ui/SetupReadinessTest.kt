package com.zoffl.mybot.ui

import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialDraft
import com.zoffl.mybot.search.SearchPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SetupReadinessTest {
    @Test
    fun chatRequiresLoadedSearchSettingsWithADefaultEngine() {
        val app = AppState(modelReadiness = ModelReadiness.Ready, deviceControlConnected = true,
            credentialStatus = CredentialStatus.Stored(CredentialKind.None))
        assertFalse(app.readiness.ready)
        assertFalse(app.copy(searchSettings = SearchPreferences(loaded = true)).readiness.ready)
        assertFalse(app.copy(searchSettings = SearchPreferences(defaultEngine = "fixture")).readiness.ready)
        assertEquals(true, app.copy(searchSettings = SearchPreferences(loaded = true, defaultEngine = "fixture")).readiness.ready)
    }

    private data class SetupCase(val model: Boolean, val adb: Boolean, val credential: CredentialStatus, val ready: Boolean)

    @Test
    fun everyPrerequisiteIsRequired() {
        val pin = CredentialStatus.Stored(CredentialKind.Pin)
        val cases = listOf(
            SetupCase(true, true, pin, true),
            SetupCase(true, true, CredentialStatus.Stored(CredentialKind.Password), true),
            SetupCase(true, true, CredentialStatus.Stored(CredentialKind.None), true),
            SetupCase(false, true, CredentialStatus.Stored(CredentialKind.None), false),
            SetupCase(true, false, CredentialStatus.Stored(CredentialKind.None), false),
            SetupCase(false, true, pin, false),
            SetupCase(true, false, pin, false),
            SetupCase(false, false, pin, false),
            SetupCase(true, true, CredentialStatus.Loading, false),
            SetupCase(true, true, CredentialStatus.Missing, false),
            SetupCase(true, true, CredentialStatus.NeedsAttention(), false),
        )
        for (case in cases) {
            assertEquals(case.ready, setupReadiness(case.model, case.adb, case.credential, true).ready)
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
