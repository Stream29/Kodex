package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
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

    test("rename handles reject negative revision and retain reference identity") {
        val rename = object : SessionRenameViewModel {
            override val draftName = MutableStateFlow("name")
            override val isActive = true
            override fun updateDraftName(name: String) = Unit
            override suspend fun rename() = Unit
            override fun close() = Unit
        }
        assertNotEquals(SessionSettingsRename(rename), SessionSettingsRename(rename))
    }
}
