package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.app.providerssettings.CompactionStrategyKind
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier

internal val KnownReasoningEfforts: List<ReasoningEffort> = listOf(
    ReasoningEffort.None,
    ReasoningEffort.Minimal,
    ReasoningEffort.Low,
    ReasoningEffort.Medium,
    ReasoningEffort.High,
    ReasoningEffort.XHigh,
    ReasoningEffort.Max,
    ReasoningEffort.Auto,
)

internal fun ServiceTier.settingsLabel(): String = when (this) {
    ServiceTier.Default -> "default"
    ServiceTier.Fast -> "fast"
    ServiceTier.Flex -> "flex"
    ServiceTier.Ultrafast -> "ultrafast"
}

internal fun RequestUserInputMode.settingsLabel(): String = when (this) {
    RequestUserInputMode.AskUser -> "ask user"
    RequestUserInputMode.NoQuestion -> "no question"
}

internal fun ProviderProtocol.settingsLabel(): String = when (this) {
    ProviderProtocol.ChatGptOAuth -> "ChatGPT OAuth"
    ProviderProtocol.CodexApi -> "Codex API"
}

internal fun ProviderCapability.settingsLabel(): String = when (this) {
    ProviderCapability.Llm -> "LLM"
    ProviderCapability.WebSearch -> "Web search"
    ProviderCapability.Image -> "Image"
}

internal fun ProviderCompactionStrategy.settingsLabel(): String = when (this) {
    ProviderCompactionStrategy.RemoteV2 -> "Remote compaction"
    is ProviderCompactionStrategy.LocalSummary ->
        summaryModel?.let { "Local summary (${it.value})" } ?: "Local summary"
    ProviderCompactionStrategy.Disabled -> "Disabled"
}

internal fun CompactionStrategyKind.settingsLabel(): String = when (this) {
    CompactionStrategyKind.RemoteV2 -> "Remote compaction"
    CompactionStrategyKind.LocalSummary -> "Local summary"
    CompactionStrategyKind.Disabled -> "Disabled"
}

internal fun ProviderSummary.choiceLabel(): String =
    if (health == ProviderHealth.RefreshFailed) "$label (refresh failed)" else label
