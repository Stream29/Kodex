package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class CliProviderListOutput(
    @SerialName("tool_routing")
    val toolRouting: ToolRoutingSettings,
    @SerialName("default_provider_id")
    val defaultProviderId: String? = null,
    val providers: List<ProviderSummary>,
)

@Serializable
internal data class CliProviderDeleteOutput(
    @SerialName("provider_id")
    val providerId: String,
    val deleted: Boolean,
)

@Serializable
internal data class CliProviderLoginOutput(
    val status: String,
    @SerialName("relogin_provider_id")
    val reloginProviderId: String? = null,
)

internal suspend fun executeProviderList(rpc: GlobalBusiness, writeStdout: (String) -> Unit): Int {
    val settings = rpc.getSettings()
    val providers = rpc.listProviders()
    writeStdout(
        CliToolJson.encodeToString(
            CliProviderListOutput.serializer(),
            CliProviderListOutput(
                toolRouting = settings.toolRouting,
                defaultProviderId = (settings.newSession.providerConfig as? AgentProviderSelection.Responses)?.providerId,
                providers = providers,
            ),
        ),
    )
    return 0
}

internal suspend fun executeProviderAddCodexApi(
    command: ProviderAddCodexApiCommand,
    rpc: GlobalBusiness,
    readStdin: () -> String,
    writeStdout: (String) -> Unit,
): Int {
    val secret = if (command.apiKeyStdin) readStdin().trim() else checkNotNull(command.apiKey).trim()
    require(secret.isNotEmpty()) { "API key must not be blank." }
    val caps = command.capabilities.toSet().ifEmpty { setOf(ProviderCapability.Llm) }
    val strategy = parseCliCompactionStrategy(command.compaction, command.summaryModel)
        ?: ProviderCompactionStrategy.LocalSummary()
    val created = rpc.upsertCodexApiProvider(
        UpsertCodexApiProviderRequest(
            id = null,
            label = command.label,
            baseUrl = command.baseUrl,
            apiKey = secret,
            capabilities = caps,
            compactionStrategy = strategy,
            imageModel = command.imageModel?.trim()?.takeIf(String::isNotEmpty),
            customModels = command.customModels,
        ),
    )
    writeStdout(CliToolJson.encodeToString(ProviderSummary.serializer(), created))
    return 0
}

internal suspend fun executeProviderUpdate(
    command: ProviderUpdateCommand,
    rpc: GlobalBusiness,
    readStdin: () -> String,
    writeStdout: (String) -> Unit,
): Int {
    val secret = when {
        command.apiKeyStdin -> readStdin().trim().also { require(it.isNotEmpty()) { "API key must not be blank." } }
        command.apiKey != null -> command.apiKey!!.trim().also { require(it.isNotEmpty()) { "API key must not be blank." } }
        else -> null
    }
    val caps = command.capabilities.takeIf { it.isNotEmpty() }?.toSet()
    val strategy = parseCliCompactionStrategy(command.compaction, command.summaryModel)
    val customModels = when {
        command.clearCustomModels -> emptyList()
        command.customModels.isNotEmpty() -> command.customModels
        else -> null
    }
    val updated = rpc.updateProvider(
        UpdateProviderRequest(
            id = command.providerId.trim(),
            label = command.label,
            capabilities = caps,
            compactionStrategy = strategy,
            baseUrl = command.baseUrl,
            apiKey = secret,
            imageModel = command.imageModel?.trim()?.takeIf(String::isNotEmpty),
            clearImageModel = command.clearImageModel,
            customModels = customModels,
        ),
    )
    writeStdout(CliToolJson.encodeToString(ProviderSummary.serializer(), updated))
    return 0
}

internal suspend fun executeProviderDelete(
    command: ProviderDeleteCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
): Int {
    val id = command.providerId.trim()
    val deleted = rpc.deleteProvider(id)
    writeStdout(
        CliToolJson.encodeToString(
            CliProviderDeleteOutput.serializer(),
            CliProviderDeleteOutput(providerId = id, deleted = deleted),
        ),
    )
    return 0
}

internal suspend fun executeProviderTest(
    command: ProviderTestCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
): Int {
    val result = rpc.testProviderConnection(command.providerId.trim())
    writeStdout(CliToolJson.encodeToString(TestProviderConnectionResult.serializer(), result))
    return if (result.ok) 0 else 1
}

internal suspend fun executeProviderModelsRefresh(
    command: ProviderModelsRefreshCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
): Int {
    val result = rpc.refreshProviderModelCatalog(command.providerId.trim())
    writeStdout(CliToolJson.encodeToString(ModelCatalogRefreshResult.serializer(), result))
    return 0
}

internal suspend fun executeProviderRouting(
    command: ProviderRoutingCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    if (command.webSearchProviderId == null && command.imageProviderId == null) {
        writeStdout(CliToolJson.encodeToString(ToolRoutingSettings.serializer(), rpc.getSettings().toolRouting))
        return 0
    }
    fun resolveValue(raw: String?, fallback: String?): String? = when {
        raw == null -> fallback
        raw.trim().equals("none", ignoreCase = true) -> null
        else -> raw.trim()
    }
    var finalRouting: ToolRoutingSettings? = null
    for (attempt in 1..4) {
        val current = rpc.getSettings()
        val nextRouting = ToolRoutingSettings(
            webSearchProviderId = resolveValue(command.webSearchProviderId, current.toolRouting.webSearchProviderId),
            imageProviderId = resolveValue(command.imageProviderId, current.toolRouting.imageProviderId),
        )
        if (current.toolRouting == nextRouting || rpc.compareAndSetSettings(current, current.copy(toolRouting = nextRouting))) {
            finalRouting = nextRouting
            break
        }
    }
    val applied = finalRouting ?: run {
        writeStderr("Failed to update tool routing due to concurrent settings changes.")
        return 1
    }
    writeStdout(CliToolJson.encodeToString(ToolRoutingSettings.serializer(), applied))
    return 0
}

internal suspend fun awaitOAuthAttempt(
    rpc: GlobalBusiness,
    target: OAuthTarget,
    subjectLabel: String,
    unconfirmedHint: String,
    writeStderr: (String) -> Unit,
    onCommitted: (OAuthChallenge) -> Int,
): Int {
    val started = rpc.startOAuthAttempt(target)
    when (val challenge = started.challenge) {
        is OAuthChallenge.DeviceCode -> {
            writeStderr("Open ${challenge.verificationUrl} in your browser and enter code: ${challenge.userCode}")
        }
        is OAuthChallenge.BrowserRedirect -> {
            writeStderr("Open ${challenge.url} in your browser to complete sign-in.")
        }
    }

    var terminal: OAuthAttemptState.Terminal? = null
    try {
        terminal = rpc.observeOAuthAttempt(started.ref)
            .firstOrNull { it is OAuthAttemptState.Terminal } as? OAuthAttemptState.Terminal
        if (terminal == null) {
            terminal = rpc.getOAuthAttempt(started.ref) as? OAuthAttemptState.Terminal
        }
    } catch (cancelled: CancellationException) {
        if (terminal == null) {
            withContext(NonCancellable) {
                runCatching { rpc.releasePendingOAuthAttempt(started.ref) }
            }
        }
        throw cancelled
    }

    return when (val resolved = terminal) {
        OAuthAttemptState.Committed -> onCommitted(started.challenge)
        OAuthAttemptState.Cancelled -> {
            writeStderr("$subjectLabel was cancelled.")
            1
        }
        OAuthAttemptState.Expired -> {
            writeStderr("$subjectLabel expired before completion.")
            1
        }
        is OAuthAttemptState.Failed -> {
            writeStderr("$subjectLabel failed (${resolved.reason}).")
            1
        }
        OAuthAttemptState.OutcomeUnknown, null -> {
            writeStderr("$subjectLabel outcome could not be confirmed; $unconfirmedHint.")
            1
        }
    }
}

internal suspend fun executeProviderLogin(
    command: ProviderLoginCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val target = command.reloginProviderId?.let { OpenAiOAuthTarget.Relogin(it.trim()) }
        ?: OpenAiOAuthTarget.CreateNew(label = command.label?.trim())
    return awaitOAuthAttempt(
        rpc = rpc,
        target = OAuthTarget.OpenAi(target),
        subjectLabel = "ChatGPT OAuth sign-in",
        unconfirmedHint = "check 'kodex provider list'",
        writeStderr = writeStderr,
    ) {
        writeStdout(
            CliToolJson.encodeToString(
                CliProviderLoginOutput.serializer(),
                CliProviderLoginOutput(
                    status = "committed",
                    reloginProviderId = (target as? OpenAiOAuthTarget.Relogin)?.credentialId,
                ),
            ),
        )
        0
    }
}
