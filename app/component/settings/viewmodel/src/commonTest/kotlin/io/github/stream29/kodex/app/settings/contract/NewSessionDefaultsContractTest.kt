package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import kotlin.test.*

val newSessionDefaultsContractTest by testSuite {
    test("state enforces revision and options without inventing another canonical defaults value") {
        val settings = KodexNewSessionSettings()
        assertFailsWith<IllegalArgumentException> {
            NewSessionSettingsState(revision = -1, settings = settings, modelOptions = listOf((settings.providerConfig as AgentProviderSelection.Responses).model))
        }
        assertFailsWith<IllegalArgumentException> {
            NewSessionSettingsState(revision = 0, settings = settings, modelOptions = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            NewSessionSettingsState(revision = 0, settings = settings, modelOptions = listOf((settings.providerConfig as AgentProviderSelection.Responses).model, (settings.providerConfig as AgentProviderSelection.Responses).model))
        }
        val valid = NewSessionSettingsState(revision = 0, settings = settings, modelOptions = listOf((settings.providerConfig as AgentProviderSelection.Responses).model))
        assertTrue(valid.active)
        assertEquals(settings, valid.copy(active = false).settings)
    }
}
