package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.*

val sessionSettingsContractTest by testSuite {
    val responsesSettings = KodexAgentSettings(
        cwd = AgentCwd("env-1", "/cwd"),
        name = "name",
        runner = AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(
                providerId = "prov-1",
                model = OpenAiModelId("current"),
                reasoningEffort = ReasoningEffort.Medium,
                serviceTier = ServiceTier.Default,
            ),
        ),
        requestUserInputMode = RequestUserInputMode.AskUser,
    )
    val acpSettings = KodexAgentSettings(
        cwd = AgentCwd("env-1", "/cwd"),
        name = "acp-session",
        runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp(clientConfigId = "acp-1")),
    )

    test("snapshot constructors enforce authoritative revision, name, environment, and compaction limit invariants") {
        assertFailsWith<IllegalArgumentException> {
            SessionSettingsSnapshot(-1, "name", responsesSettings, true)
        }
        assertFailsWith<IllegalArgumentException> {
            SessionSettingsSnapshot(0, "  ", responsesSettings, true)
        }
        assertFailsWith<IllegalArgumentException> {
            SessionSettingsSnapshot(0, "name", responsesSettings.copy(cwd = responsesSettings.cwd.copy(environmentId = " ")), true)
        }
        assertFailsWith<IllegalArgumentException> {
            SessionSettingsSnapshot(0, "name", responsesSettings.copy(autoCompactionTokenLimit = 0L), true)
        }
    }

    test("frontend options must be unique and include exact stored model for Responses, while Acp allows empty modelOptions") {
        val responsesSnapshot = SessionSettingsSnapshot(0, "name", responsesSettings, true)
        val responsesModel = (responsesSettings.runner as AgentRunnerSettings.Responses).providerConfig.model
        assertFailsWith<IllegalArgumentException> {
            SessionSettingsState.Available(responsesSnapshot, modelOptions = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            SessionSettingsState.Available(responsesSnapshot, modelOptions = listOf(responsesModel, responsesModel))
        }
        assertEquals(
            responsesSnapshot,
            SessionSettingsState.Available(responsesSnapshot, modelOptions = listOf(responsesModel)).snapshot,
        )

        val acpSnapshot = SessionSettingsSnapshot(0, "acp-session", acpSettings, true)
        assertEquals(acpSnapshot, SessionSettingsState.Available(acpSnapshot, modelOptions = emptyList()).snapshot)
    }

    test("owned handles reject negative revision and retain reference identity") {
        val directory = object : WorkingDirectoryViewModel {
            override val picker: DirectoryPickerViewModel get() = error("This invariant test never renders a browser.")
            override val isActive = true
            override suspend fun select(directory: String) = Unit
            override fun close() = Unit
        }
        val rename = object : SessionRenameViewModel {
            override val draftName = MutableStateFlow("name")
            override val isActive = true
            override fun updateDraftName(name: String) = Unit
            override suspend fun rename() = Unit
            override fun close() = Unit
        }
        assertFailsWith<IllegalArgumentException> { SessionWorkingDirectoryPicker(-1, directory) }
        assertFailsWith<IllegalArgumentException> { SessionSettingsRename(-1, rename) }
        assertNotEquals(SessionWorkingDirectoryPicker(0, directory), SessionWorkingDirectoryPicker(0, directory))
        assertNotEquals(SessionSettingsRename(0, rename), SessionSettingsRename(0, rename))
    }
}
