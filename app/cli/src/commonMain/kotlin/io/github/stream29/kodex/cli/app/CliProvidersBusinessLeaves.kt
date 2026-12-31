package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.validateConfiguration
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.cli.contract.CliArguments
import io.github.stream29.kodex.cli.contract.CliJson
import io.github.stream29.kodex.cli.contract.CliProviderListOutput
import io.github.stream29.kodex.cli.contract.CliRenderedOutput
import io.github.stream29.kodex.cli.contract.CliSettingsFormatException
import io.github.stream29.kodex.cli.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.contract.cliOperationBusinessFailureOutput
import io.github.stream29.kodex.cli.contract.cliOperationErrorCode
import io.github.stream29.kodex.cli.contract.cliOperationFailureOutput
import io.github.stream29.kodex.cli.contract.cliOperationSuccessOutput
import io.github.stream29.kodex.cli.contract.cliOwner
import io.github.stream29.kodex.cli.contract.decodeCliSettingsDocument
import io.github.stream29.kodex.cli.contract.projectProviderCatalogEntryResult
import io.github.stream29.kodex.cli.contract.projectProviderDeleteResult
import io.github.stream29.kodex.cli.contract.projectProviderModelsRefreshResult
import io.github.stream29.kodex.cli.contract.projectProviderTestOutput
import io.github.stream29.kodex.cli.contract.projectResourceScopeTransferResult
import io.github.stream29.kodex.cli.contract.toCliOperationOutcome
import io.github.stream29.kodex.cli.contract.withCliOwner
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.openai.MaxEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.MinEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.parseEffectiveContextWindowPercent
import io.github.stream29.kodex.openai.parseHumanTokenCount
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.UpdateProviderWireRequest
import io.github.stream29.kodex.rpc.models.UpsertApiKeyProviderWireRequest
import io.github.stream29.kodex.rpc.models.effective
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Registers the 12 R5 `llm` (legacy `Provider*` command IDs, CLI17) business leaves over
 * [GlobalBusiness] (`G89`–`G93`, `G95`–`G96`, `G132`, `G134`–`G135`, `G145`, `G25`, `OA-SSE`,
 * `OA-REL`), preserving CLI17 `provider_*` error phases, masked summaries, secret hygiene,
 * CAS conflict semantics, and no-replay failure boundaries.
 */
internal fun CliBusinessLeafRegistryBuilder.registerProvidersLeaves() {
    command(CliCommandId.ProviderList) { context, _ ->
        val settings = context.subjectGlobal().getSharedSettings().effective
        val defaultProviderId = when (val runner = (settings.defaultRunner as? SettingChoice.Set)?.value) {
            is Recorded.Current -> (runner.value as? LlmConfig.Structured)?.providerId
            is Recorded.Legacy -> runner.value.providerId
            null -> null
        }
        val providers = context.global.getProvidersFlow().first()
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliProviderListOutput.serializer(),
                CliProviderListOutput(
                    toolRouting = settings.toToolRoutingSettings(),
                    defaultProviderId = defaultProviderId,
                    items = providers.map(::projectProviderSummary),
                ),
            ),
        )
    }

    command(CliCommandId.ProviderAddCodexApi) { context, arguments ->
        executeAddApiKeyProvider(
            protocol = ProviderProtocol.CodexApi,
            commandId = CliCommandId.ProviderAddCodexApi,
            context = context,
            arguments = arguments,
        )
    }

    command(CliCommandId.ProviderAddDeepSeekResponses) { context, arguments ->
        executeAddApiKeyProvider(
            protocol = ProviderProtocol.DeepSeekResponses,
            commandId = CliCommandId.ProviderAddDeepSeekResponses,
            context = context,
            arguments = arguments,
        )
    }

    command(CliCommandId.ProviderAddGeminiInteractions) { context, arguments ->
        val label = arguments.option("--label")?.trim()?.takeIf(String::isNotEmpty)
            ?: throw CliBusinessUsageException("Missing or blank --label.")
        val store = arguments.option("--store")?.let {
            it.toBooleanStrictOrNull() ?: throw CliBusinessUsageException("--store must be true or false.")
        }
        val extraModelIds = parseExtraModelIdsOption(arguments.values("--extra-model"))
        val modelOverrides = parseModelOverridesArgs(arguments) ?: emptyList()
        val scope = arguments.requireProviderWriteScope()
        try {
            ProviderProtocol.GeminiInteractions.validateConfiguration(
                capabilities = setOf(ProviderCapability.Llm),
                strategy = ProviderCompactionStrategy.Disabled,
                imageModel = null,
                extraModelIds = extraModelIds,
                modelOverrides = modelOverrides,
            )
        } catch (invalid: IllegalArgumentException) {
            throw CliBusinessUsageException(invalid.message ?: "Invalid Gemini provider configuration.")
        }
        val resolved = context.resolveTextSlotForCommand(CliCommandId.ProviderAddGeminiInteractions, arguments)
        val created = when (val slot = resolved.slot) {
            is CliResolvedTextSlot.InlineText -> {
                val request = try {
                    UpsertApiKeyProviderRequest(
                        scope = scope,
                        label = label,
                        protocol = ProviderProtocol.GeminiInteractions,
                        apiKey = slot.text,
                        extraModelIds = extraModelIds,
                        modelOverrides = modelOverrides,
                        geminiStore = store,
                    )
                } catch (invalid: IllegalArgumentException) {
                    throw CliBusinessUsageException(invalid.message ?: "Invalid provider configuration.")
                }
                context.global.upsertApiKeyProvider(request)
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                val fileRef = buildProviderRemoteFileRef(context, slot.rawPath)
                val request = try {
                    UpsertApiKeyProviderWireRequest(
                        scope = scope,
                        label = label,
                        protocol = ProviderProtocol.GeminiInteractions,
                        apiKey = null,
                        extraModelIds = extraModelIds,
                        modelOverrides = modelOverrides,
                        geminiStore = store,
                        apiKeyFile = fileRef,
                        callerHint = context.callerHintOrNull,
                    )
                } catch (invalid: IllegalArgumentException) {
                    throw CliBusinessUsageException(invalid.message ?: "Invalid provider configuration.")
                }
                context.global.upsertApiKeyProviderRequest(request)
            }
            CliResolvedTextSlot.Absent -> throw CliBusinessUsageException("API key input is required.")
        }
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectProviderSummary(created)))
    }

    command(CliCommandId.ProviderUpdate) { context, arguments ->
        if (arguments.values("--custom-model").isNotEmpty()) {
            throw CliBusinessUsageException(RetiredCustomModelMessage)
        }
        if (arguments.flag("--clear-custom-models")) {
            throw CliBusinessUsageException(
                "--clear-custom-models has been retired. Use --clear-extra-models and/or --clear-model-overrides instead.",
            )
        }
        val providerId = arguments.requireSingleProviderId()
        val inlineKey = arguments.option("--api-key")
        if (inlineKey != null && inlineKey.isBlank()) {
            throw CliBusinessUsageException("API key must not be blank.")
        }
        val imageModel = arguments.option("--image-model")
        val clearImageModel = arguments.flag("--clear-image-model")
        val extraModelValues = arguments.values("--extra-model")
        val clearExtraModels = arguments.flag("--clear-extra-models")
        val clearModelOverrides = arguments.flag("--clear-model-overrides")
        val strategy = parseCompactionStrategy(arguments.option("--compaction"), arguments.option("--summary-model"))
        val label = arguments.option("--label")?.trim()?.also {
            if (it.isEmpty()) throw CliBusinessUsageException("Provider label must not be blank.")
        }
        val baseUrl = arguments.option("--base-url")?.trim()?.also {
            if (it.isEmpty()) throw CliBusinessUsageException("Base URL must not be blank.")
        }
        val capabilities = arguments.values("--capability")
            .takeIf { it.isNotEmpty() }
            ?.map(::parseProviderCapability)
            ?.toSet()
        val imageModelPatch = when {
            clearImageModel -> ProviderImageModelPatch(null)
            imageModel != null -> ProviderImageModelPatch(
                imageModel.trim().also { if (it.isEmpty()) throw CliBusinessUsageException("Image model must not be blank.") },
            )
            else -> null
        }
        val extraModelIds = when {
            clearExtraModels -> emptyList()
            extraModelValues.isNotEmpty() -> parseExtraModelIdsOption(extraModelValues)
            else -> null
        }
        val modelOverrides = if (clearModelOverrides) emptyList() else parseModelOverridesArgs(arguments)
        val geminiStore = arguments.option("--store")?.let {
            it.toBooleanStrictOrNull() ?: throw CliBusinessUsageException("--store must be true or false.")
        }
        val scope = arguments.requireProviderWriteScope()
        val resolved = context.resolveTextSlotForCommand(CliCommandId.ProviderUpdate, arguments)
        val updated = when (val slot = resolved.slot) {
            is CliResolvedTextSlot.RemoteFileRef -> {
                val fileRef = buildProviderRemoteFileRef(context, slot.rawPath)
                val request = try {
                    UpdateProviderWireRequest(
                        scope = scope,
                        id = providerId,
                        label = label,
                        baseUrl = baseUrl,
                        apiKey = null,
                        capabilities = capabilities,
                        compactionStrategy = strategy,
                        imageModel = imageModelPatch,
                        extraModelIds = extraModelIds,
                        modelOverrides = modelOverrides,
                        geminiStore = geminiStore,
                        apiKeyFile = fileRef,
                        callerHint = context.callerHintOrNull,
                    )
                } catch (invalid: IllegalArgumentException) {
                    throw CliBusinessUsageException(invalid.message ?: "Invalid provider update.")
                }
                context.global.updateProviderRequest(request)
            }
            is CliResolvedTextSlot.InlineText,
            CliResolvedTextSlot.Absent,
            -> {
                val secret = if (slot is CliResolvedTextSlot.InlineText) slot.text else null
                val request = try {
                    UpdateProviderRequest(
                        scope = scope,
                        id = providerId,
                        label = label,
                        baseUrl = baseUrl,
                        apiKey = secret,
                        capabilities = capabilities,
                        compactionStrategy = strategy,
                        imageModel = imageModelPatch,
                        extraModelIds = extraModelIds,
                        modelOverrides = modelOverrides,
                        geminiStore = geminiStore,
                    )
                } catch (invalid: IllegalArgumentException) {
                    throw CliBusinessUsageException(invalid.message ?: "Invalid provider update.")
                }
                context.global.updateProvider(request)
            }
        }
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectProviderSummary(updated)))
    }

    command(CliCommandId.ProviderDelete) { context, arguments ->
        val providerId = arguments.requireSingleProviderId()
        val scope = arguments.requireProviderWriteScope()
        val deleted = context.global.deleteProvider(providerId, scope)
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(projectProviderDeleteResult(providerId = providerId, deleted = deleted)),
        )
    }

    command(CliCommandId.ProviderTest) { context, arguments ->
        val providerId = arguments.requireSingleProviderId()
        val scope = arguments.requireProviderWriteScope()
        val result = context.global.testProviderConnection(providerId, scope)
        CliBusinessOutput.Rendered(projectProviderTestOutput(result))
    }

    command(CliCommandId.ProviderRouting) { context, arguments ->
        val webSearch = arguments.option("--web-search")
        val image = arguments.option("--image")
        if (webSearch != null && webSearch.isBlank()) {
            throw CliBusinessUsageException("Provider ID must not be blank.")
        }
        if (image != null && image.isBlank()) {
            throw CliBusinessUsageException("Provider ID must not be blank.")
        }
        val hasExplicitScope = arguments.flag("--scope")
        val scope = if (webSearch != null || image != null || hasExplicitScope) {
            arguments.requireProviderWriteScope()
        } else {
            null
        }
        val subjectGlobal = context.subjectGlobal()
        val current = subjectGlobal.getSharedSettings()
        if (scope == null) {
            return@command CliBusinessOutput.Rendered(
                cliOperationSuccessOutput(ToolRoutingSettings.serializer(), current.effective.toToolRoutingSettings()),
            )
        }
        val patch = if (scope == ResourceScope.User) current.userPatch else current.tenantPatch
        val next = patch.copy(
            webSearchProvider = resolveRoutingChoice(webSearch, patch.webSearchProvider),
            imageProvider = resolveRoutingChoice(image, patch.imageProvider),
        )
        if (webSearch != null || image != null) {
            val saved = when (scope) {
                ResourceScope.User -> subjectGlobal.compareAndSetUserSettings(
                    CompareAndSetUserSettingsRequest(
                        expectedRevision = current.userRevision,
                        patch = next,
                        rejectedTenantContextDirs = current.rejectedTenantContextDirs,
                        userCustomContextDirs = current.userCustomContextDirs,
                    ),
                )
                ResourceScope.Tenant -> subjectGlobal.compareAndSetTenantSettings(
                    CompareAndSetTenantSettingsRequest(
                        expectedRevision = current.tenantRevision,
                        patch = next,
                        tenantContextDirs = current.tenantContextDirs,
                    ),
                )
            }
            if (saved == null) {
                return@command CliBusinessOutput.Rendered(
                    cliOperationFailureOutput(
                        code = "settings_conflict",
                        message = "Settings changed. Read the layer again before retrying.",
                        phase = "settings",
                        outcome = CliOperationOutcome.Rejected,
                        statusCode = 409,
                    ),
                )
            }
        }
        val choiceSerializer = SettingChoice.serializer(String.serializer())
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                buildJsonObject {
                    put("webSearchProvider", CliJson.encodeToJsonElement(choiceSerializer, next.webSearchProvider))
                    put("imageProvider", CliJson.encodeToJsonElement(choiceSerializer, next.imageProvider))
                },
            ),
        )
    }

    command(CliCommandId.ProviderModelsList) { context, arguments ->
        val providerId = arguments.requireSingleProviderId()
        val catalogs = context.global.getProviderCatalogsFlow().first()
        val entry = catalogs.firstOrNull { it.provider.id == providerId }
            ?: return@command CliBusinessOutput.Rendered(
                cliOperationBusinessFailureOutput(
                    code = BusinessErrorCode.CREDENTIAL_NOT_FOUND,
                    phase = context.operationPhase,
                    outcome = CliOperationOutcome.Rejected,
                ),
            )
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectProviderCatalogEntryResult(entry)))
    }

    command(CliCommandId.ProviderModelsRefresh) { context, arguments ->
        val providerId = arguments.requireSingleProviderId()
        val scope = arguments.requireProviderWriteScope()
        val refreshed = context.global.refreshProviderModelCatalog(providerId, scope)
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectProviderModelsRefreshResult(refreshed)))
    }

    command(CliCommandId.ProviderLogin) { context, arguments ->
        executeProviderLogin(context, arguments)
    }

    command(CliCommandId.ProviderTransferScope) { context, arguments ->
        val providerId = arguments.requireSingleProviderId()
        val targetScope = (arguments.parsed as? ParsedStaticArgs.TargetScope)?.value
            ?: throw CliBusinessUsageException("Missing or invalid --target-scope.")
        val ref = ResourceRef.Provider(providerId)
        val owner = context.global.transferResourceScope(ref, targetScope)
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectResourceScopeTransferResult(ref, owner)))
    }
}

private const val RetiredCustomModelMessage: String =
    "--custom-model has been retired. Use --extra-model <ID> to add catalog model IDs " +
        "and --model-override '<PATTERN>:ctx=...,pct=...,auto_compact=...' (or --model-override-json <JSON>) to override model limits."

private suspend fun executeAddApiKeyProvider(
    protocol: ProviderProtocol,
    commandId: CliCommandId,
    context: CliBusinessLeafContext,
    arguments: CliArguments,
): CliBusinessOutput {
    if (arguments.values("--custom-model").isNotEmpty()) {
        throw CliBusinessUsageException(RetiredCustomModelMessage)
    }
    val label = arguments.option("--label")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw CliBusinessUsageException("Missing or blank --label.")
    val baseUrl = arguments.option("--base-url")?.trim()
    if ((baseUrl ?: protocol.defaultBaseUrl).isNullOrBlank()) {
        throw CliBusinessUsageException("Missing or blank --base-url.")
    }
    val capabilities = arguments.values("--capability")
        .map(::parseProviderCapability)
        .toSet()
        .ifEmpty { setOf(ProviderCapability.Llm) }
    val strategy = parseCompactionStrategy(arguments.option("--compaction"), arguments.option("--summary-model"))
        ?: ProviderCompactionStrategy.LocalSummary()
    val extraModelIds = parseExtraModelIdsOption(arguments.values("--extra-model"))
    val modelOverrides = parseModelOverridesArgs(arguments) ?: emptyList()
    val imageModel = arguments.option("--image-model")?.trim()?.takeIf(String::isNotEmpty)
    val scope = arguments.requireProviderWriteScope()
    try {
        protocol.validateConfiguration(capabilities, strategy, imageModel, extraModelIds, modelOverrides)
    } catch (invalid: IllegalArgumentException) {
        throw CliBusinessUsageException(invalid.message ?: "Invalid provider configuration.")
    }
    val resolved = context.resolveTextSlotForCommand(commandId, arguments)
    val created = when (val slot = resolved.slot) {
        is CliResolvedTextSlot.InlineText -> {
            val request = try {
                UpsertApiKeyProviderRequest(
                    scope = scope,
                    protocol = protocol,
                    id = null,
                    label = label,
                    baseUrl = baseUrl,
                    apiKey = slot.text,
                    capabilities = capabilities,
                    compactionStrategy = strategy,
                    imageModel = imageModel,
                    extraModelIds = extraModelIds,
                    modelOverrides = modelOverrides,
                )
            } catch (invalid: IllegalArgumentException) {
                throw CliBusinessUsageException(invalid.message ?: "Invalid provider configuration.")
            }
            context.global.upsertApiKeyProvider(request)
        }
        is CliResolvedTextSlot.RemoteFileRef -> {
            val fileRef = buildProviderRemoteFileRef(context, slot.rawPath)
            val request = try {
                UpsertApiKeyProviderWireRequest(
                    scope = scope,
                    protocol = protocol,
                    id = null,
                    label = label,
                    baseUrl = baseUrl,
                    apiKey = null,
                    capabilities = capabilities,
                    compactionStrategy = strategy,
                    imageModel = imageModel,
                    extraModelIds = extraModelIds,
                    modelOverrides = modelOverrides,
                    apiKeyFile = fileRef,
                    callerHint = context.callerHintOrNull,
                )
            } catch (invalid: IllegalArgumentException) {
                throw CliBusinessUsageException(invalid.message ?: "Invalid provider configuration.")
            }
            context.global.upsertApiKeyProviderRequest(request)
        }
        CliResolvedTextSlot.Absent -> throw CliBusinessUsageException("API key input is required.")
    }
    return CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectProviderSummary(created)))
}

private suspend fun executeProviderLogin(
    context: CliBusinessLeafContext,
    arguments: CliArguments,
): CliBusinessOutput {
    val label = arguments.option("--label")?.trim()?.also {
        if (it.isEmpty()) throw CliBusinessUsageException("Provider label must not be blank.")
    }
    val reloginId = arguments.option("--relogin")?.trim()?.also {
        if (it.isEmpty()) throw CliBusinessUsageException("Provider ID must not be blank.")
    }
    if (label != null && reloginId != null) {
        throw CliBusinessUsageException("--label and --relogin are mutually exclusive.")
    }
    val scope = arguments.requireProviderWriteScope()
    val target = OAuthTarget.OpenAi(
        reloginId?.let { OpenAiOAuthTarget.Relogin(it) } ?: OpenAiOAuthTarget.CreateNew(label),
    )

    context.operationPhase = "oauth_start"
    val started = try {
        context.global.startOAuthAttempt(target, scope)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: BusinessCallException) {
        if (failure.isPreStartUpgradeRequired()) throw failure
        return CliBusinessOutput.Rendered(formatProviderOAuthStartFailure(failure, target, context.config.token))
    } catch (_: Exception) {
        return CliBusinessOutput.Rendered(
            cliOperationFailureOutput(
                code = "internal",
                message = "Unable to prepare ChatGPT OAuth sign-in.",
                phase = "oauth_start",
                outcome = CliOperationOutcome.Unknown,
                statusCode = 500,
            ),
        )
    }

    // Attempt started on server: forbid 426 re-entry or repeating startOAuthAttempt.
    context.markWriteOrStreamStarted()
    val promptWritten = context.writeStderr(formatOAuthChallengePrompt(started.challenge) + "\n")
    if (!promptWritten) {
        // Broken stderr writer: never release or cancel the started attempt and never restart login.
        return CliBusinessOutput.Streamed(exitCode = 1)
    }

    context.operationPhase = "oauth_observe"
    val terminal = try {
        context.global.observeOAuthAttempt(started.ref)
            .filterIsInstance<OAuthAttemptState.Terminal>()
            .firstOrNull()
    } catch (cancelled: CancellationException) {
        // Disconnection or local cancellation must never release or cancel the active OAuth attempt.
        throw cancelled
    } catch (failure: BusinessCallException) {
        return CliBusinessOutput.Rendered(
            handleProviderOAuthObserveCallFailure(context.global, started.ref, failure),
        )
    } catch (_: Exception) {
        releasePendingOAuthSafely(context.global, started.ref)
        return CliBusinessOutput.Rendered(
            cliOperationFailureOutput(
                code = "internal",
                message = "ChatGPT OAuth sign-in failed; check 'kodex llm list'.",
                phase = "oauth_observe",
                outcome = CliOperationOutcome.Unknown,
                statusCode = 500,
            ),
        )
    }

    if (terminal == null) {
        return CliBusinessOutput.Rendered(
            cliOperationFailureOutput(
                code = "oauth_outcome_unknown",
                message = "ChatGPT OAuth sign-in outcome could not be confirmed; check 'kodex llm list'.",
                phase = "oauth_observe",
                outcome = CliOperationOutcome.Unknown,
            ),
        )
    }

    context.operationPhase = "oauth"
    return CliBusinessOutput.Rendered(
        when (terminal) {
            OAuthAttemptState.Committed -> cliOperationSuccessOutput(
                buildJsonObject {
                    put("status", "committed")
                    put("relogin_provider_id", reloginId?.let(::JsonPrimitive) ?: JsonNull)
                },
            )
            OAuthAttemptState.Cancelled -> cliOperationFailureOutput(
                code = "oauth_cancelled",
                message = "ChatGPT OAuth sign-in was cancelled.",
                phase = "oauth",
                outcome = CliOperationOutcome.Failed,
            )
            OAuthAttemptState.Expired -> cliOperationFailureOutput(
                code = "oauth_expired",
                message = "ChatGPT OAuth sign-in expired before completion.",
                phase = "oauth",
                outcome = CliOperationOutcome.Failed,
            )
            is OAuthAttemptState.Failed -> cliOperationFailureOutput(
                code = "oauth_failed",
                message = "ChatGPT OAuth sign-in failed (${terminal.reason}).",
                phase = "oauth",
                outcome = CliOperationOutcome.Failed,
            )
            OAuthAttemptState.OutcomeUnknown -> cliOperationFailureOutput(
                code = "oauth_outcome_unknown",
                message = "ChatGPT OAuth sign-in outcome could not be confirmed; check 'kodex llm list'.",
                phase = "oauth",
                outcome = CliOperationOutcome.Unknown,
            )
        },
    )
}

private suspend fun handleProviderOAuthObserveCallFailure(
    global: GlobalBusiness,
    ref: AttemptRef,
    failure: BusinessCallException,
): CliRenderedOutput {
    val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
    if (reported != null) {
        if (shouldReleaseOAuthPendingOnFailure(reported.code)) {
            releasePendingOAuthSafely(global, ref)
        }
        val outcome = if (reported.effect == BusinessEffect.Partial) {
            CliOperationOutcome.Failed
        } else {
            CliOperationOutcome.Unknown
        }
        return cliOperationFailureOutput(
            code = reported.code.cliOperationErrorCode(),
            message = "ChatGPT OAuth sign-in outcome could not be confirmed (${reported.code.name}); check 'kodex llm list'.",
            phase = "oauth_observe",
            outcome = outcome,
            statusCode = reported.code.status,
        )
    }
    return cliOperationFailureOutput(
        code = failure.reportedError?.code?.cliOperationErrorCode() ?: "oauth_outcome_unknown",
        message = "ChatGPT OAuth sign-in outcome could not be confirmed; check 'kodex llm list'.",
        phase = "oauth_observe",
        outcome = CliOperationOutcome.Unknown,
        statusCode = failure.reportedError?.code?.status ?: 503,
    )
}

private suspend fun releasePendingOAuthSafely(global: GlobalBusiness, ref: AttemptRef) {
    currentCoroutineContext().ensureActive()
    withContext(NonCancellable) {
        runCatching { global.releasePendingOAuthAttempt(ref) }
    }
}

private fun shouldReleaseOAuthPendingOnFailure(code: BusinessErrorCode): Boolean =
    code != BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE &&
        code != BusinessErrorCode.UNAUTHENTICATED &&
        code != BusinessErrorCode.FORBIDDEN &&
        code != BusinessErrorCode.UPGRADE_REQUIRED

private fun formatOAuthChallengePrompt(challenge: OAuthChallenge): String = when (challenge) {
    is OAuthChallenge.DeviceCode ->
        "Open ${challenge.verificationUrl} in your browser and enter code: ${challenge.userCode}"
    is OAuthChallenge.BrowserRedirect ->
        "Open ${challenge.url} in your browser to complete sign-in."
}

private fun formatProviderOAuthStartFailure(
    failure: BusinessCallException,
    target: OAuthTarget.OpenAi,
    token: String,
): CliRenderedOutput {
    val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
    if (reported != null) {
        val detail = reported.detailsMessageOrNull()?.redactCliDiagnostic(listOf(token))
        val message = when (reported.code) {
            BusinessErrorCode.OAUTH_BUSY -> "Another sign-in for this target is already in progress."
            BusinessErrorCode.INVALID_OAUTH_TARGET -> detail ?: "OAuth is not configured for this provider target."
            BusinessErrorCode.UNAVAILABLE -> detail ?: "OAuth sign-in is temporarily unavailable."
            BusinessErrorCode.CREDENTIAL_NOT_FOUND -> detail ?: when (target.target) {
                is OpenAiOAuthTarget.Relogin -> "Provider credential to re-authenticate was not found."
                is OpenAiOAuthTarget.CreateNew -> "OAuth target was not found."
            }
            else -> detail ?: "Unable to start OAuth sign-in (${reported.code.name})."
        }
        return cliOperationFailureOutput(
            code = reported.code.cliOperationErrorCode(),
            message = message,
            phase = "oauth_start",
            outcome = reported.effect.toCliOperationOutcome(),
            statusCode = reported.code.status,
        )
    }
    return when (failure.failure) {
        BusinessCallFailure.NotSent -> cliOperationFailureOutput(
            code = "not_sent",
            message = "Unable to prepare ChatGPT OAuth sign-in.",
            phase = "oauth_start",
            outcome = CliOperationOutcome.Rejected,
            statusCode = 503,
        )
        BusinessCallFailure.Unconfirmed,
        BusinessCallFailure.Transient,
        -> cliOperationFailureOutput(
            code = failure.reportedError?.code?.cliOperationErrorCode() ?: "unconfirmed",
            message = "Unable to confirm ChatGPT OAuth sign-in start; check 'kodex llm list'.",
            phase = "oauth_start",
            outcome = CliOperationOutcome.Unknown,
            statusCode = failure.reportedError?.code?.status ?: 503,
        )
        is BusinessCallFailure.Reported -> error("Handled above.")
    }
}

private fun BusinessCallException.isPreStartUpgradeRequired(): Boolean {
    val reported = (failure as? BusinessCallFailure.Reported)?.error ?: return false
    if (reported.code != BusinessErrorCode.UPGRADE_REQUIRED) return false
    return reported.effect == null || reported.effect == BusinessEffect.NotApplied
}

private fun BusinessError.detailsMessageOrNull(): String? {
    val obj = details as? JsonObject ?: return null
    val primitive = obj["message"] as? JsonPrimitive ?: return null
    return primitive.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
}

private fun projectProviderSummary(provider: ProviderSummary): JsonObject =
    CliJson.encodeToJsonElement(ProviderSummary.serializer(), provider).withCliOwner(provider.owner.cliOwner())

private fun EffectiveSharedSettings.toToolRoutingSettings(): ToolRoutingSettings = ToolRoutingSettings(
    webSearchProviderId = (webSearchProvider as? SettingChoice.Set)?.value,
    imageProviderId = (imageProvider as? SettingChoice.Set)?.value,
)

private fun resolveRoutingChoice(raw: String?, previous: SettingChoice<String>): SettingChoice<String> = when {
    raw == null -> previous
    raw.isBlank() -> throw CliBusinessUsageException("Provider ID must not be blank.")
    raw.trim().equals("none", ignoreCase = true) -> SettingChoice.Unset
    raw.trim().equals("default", ignoreCase = true) -> SettingChoice.Default
    else -> SettingChoice.Set(raw.trim())
}

private fun CliArguments.requireSingleProviderId(): String =
    positionals.singleOrNull()?.trim()?.takeIf(String::isNotEmpty)
        ?: throw CliBusinessUsageException("Provider ID must not be blank.")

private fun CliArguments.requireProviderWriteScope(): ResourceScope =
    writeScopeOrNull ?: throw CliBusinessUsageException("Invalid --scope value; expected 'user' or 'tenant'.")

private fun buildProviderRemoteFileRef(context: CliBusinessLeafContext, rawPath: String): RemoteFileRef {
    if (rawPath.isBlank() || '\u0000' in rawPath) {
        throw CliBusinessUsageException("--file must not be blank or contain NUL bytes.")
    }
    val safeWorkingDir = context.workingDirectory?.takeIf { it.isNotBlank() && '\u0000' !in it }
    return if (safeWorkingDir == context.workingDirectory?.takeIf(String::isNotBlank)) {
        context.remoteFileRef(rawPath)
    } else {
        RemoteFileRef(path = rawPath, environment = null, callerCwd = safeWorkingDir)
    }
}

private fun parseProviderCapability(raw: String): ProviderCapability = when (raw.trim().lowercase()) {
    "llm" -> ProviderCapability.Llm
    "web_search", "web-search", "websearch" -> ProviderCapability.WebSearch
    "image" -> ProviderCapability.Image
    else -> throw CliBusinessUsageException("Unknown capability '$raw'; expected llm, web_search, or image.")
}

private fun parseCompactionStrategy(mode: String?, retiredModel: String?): ProviderCompactionStrategy? {
    if (retiredModel != null) {
        throw CliBusinessUsageException("--summary-model has been retired. Remove it; local_summary now uses local Handoff.")
    }
    val normalized = mode?.trim()?.lowercase() ?: return null
    return when (normalized) {
        "remote_v2", "remote-v2", "remotev2" -> ProviderCompactionStrategy.RemoteV2
        "local_summary", "local-summary", "localsummary" -> ProviderCompactionStrategy.LocalSummary()
        "disabled" -> ProviderCompactionStrategy.Disabled
        else -> throw CliBusinessUsageException(
            "Unknown compaction strategy '$mode'; expected remote_v2, local_summary, or disabled.",
        )
    }
}

private fun parseExtraModelIdsOption(rawValues: List<String>): List<OpenAiModelId> {
    val ids = rawValues.map { raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw CliBusinessUsageException("Extra model ID must not be blank.")
        OpenAiModelId(trimmed)
    }
    try {
        validateExtraModelIds(ids)
    } catch (invalid: IllegalArgumentException) {
        throw CliBusinessUsageException(invalid.message ?: "Invalid --extra-model list.")
    }
    return ids
}

private fun parseModelOverridesArgs(arguments: CliArguments): List<ProviderModelOverrideRule>? {
    val overrideValues = arguments.values("--model-override")
    val overrideJson = arguments.option("--model-override-json")
    if (overrideValues.isNotEmpty() && overrideJson != null) {
        throw CliBusinessUsageException("Cannot combine --model-override with --model-override-json.")
    }
    return when {
        overrideJson != null -> parseModelOverridesJson(overrideJson)
        overrideValues.isNotEmpty() -> parseModelOverridesOption(overrideValues)
        else -> null
    }
}

private fun parseModelOverridesOption(rawValues: List<String>): List<ProviderModelOverrideRule> {
    val rules = rawValues.map(::parseModelOverrideRuleSpec)
    try {
        validateModelOverrideRules(rules)
    } catch (invalid: IllegalArgumentException) {
        throw CliBusinessUsageException(invalid.message ?: "Invalid --model-override rules.")
    }
    return rules
}

private fun parseModelOverrideRuleSpec(raw: String): ProviderModelOverrideRule {
    val colon = raw.lastIndexOf(':')
    if (colon <= 0 || colon == raw.lastIndex) {
        throw CliBusinessUsageException("Invalid --model-override '$raw': expected '<PATTERN>:ctx=...,pct=...,auto_compact=...'.")
    }
    val pattern = raw.substring(0, colon).trim()
    if (pattern.isEmpty()) {
        throw CliBusinessUsageException("Invalid --model-override '$raw': pattern must not be blank.")
    }
    val specPart = raw.substring(colon + 1).trim()
    if (specPart.isEmpty()) {
        throw CliBusinessUsageException("Invalid --model-override '$raw': at least one field (ctx, pct, auto_compact) is required.")
    }
    var contextWindow: Long? = null
    var effectivePercent: Long? = null
    var autoCompactionLimit: Long? = null
    for (entry in specPart.split(',')) {
        val trimmedEntry = entry.trim()
        if (trimmedEntry.isEmpty()) throw CliBusinessUsageException("Invalid --model-override '$raw': empty field entry.")
        val eq = trimmedEntry.indexOf('=')
        if (eq <= 0 || eq == trimmedEntry.lastIndex) {
            throw CliBusinessUsageException("Invalid --model-override field '$trimmedEntry': expected key=value.")
        }
        val key = trimmedEntry.substring(0, eq).trim().lowercase()
        val value = trimmedEntry.substring(eq + 1).trim()
        when (key) {
            "ctx", "context_window", "contextwindow" -> {
                if (contextWindow != null) throw CliBusinessUsageException("Duplicate ctx field in --model-override '$raw'.")
                contextWindow = parseHumanTokenCount(value)
                    ?: throw CliBusinessUsageException("Invalid ctx token count '$value' in --model-override '$raw'.")
            }
            "pct", "effective_context_window_percent", "usable_pct" -> {
                if (effectivePercent != null) throw CliBusinessUsageException("Duplicate pct field in --model-override '$raw'.")
                effectivePercent = parseEffectiveContextWindowPercent(value)
                    ?: throw CliBusinessUsageException(
                        "Invalid pct '$value' in --model-override '$raw': expected integer " +
                            "$MinEffectiveContextWindowPercent..$MaxEffectiveContextWindowPercent.",
                    )
            }
            "auto_compact", "auto-compact", "auto_compaction_token_limit", "autocompact" -> {
                if (autoCompactionLimit != null) {
                    throw CliBusinessUsageException("Duplicate auto_compact field in --model-override '$raw'.")
                }
                autoCompactionLimit = parseHumanTokenCount(value)
                    ?: throw CliBusinessUsageException("Invalid auto_compact token count '$value' in --model-override '$raw'.")
            }
            else -> throw CliBusinessUsageException(
                "Unknown --model-override field '$key' in '$raw'; expected ctx, pct, or auto_compact.",
            )
        }
    }
    return try {
        ProviderModelOverrideRule(
            pattern = pattern,
            contextWindow = contextWindow,
            effectiveContextWindowPercent = effectivePercent,
            autoCompactionTokenLimit = autoCompactionLimit,
        )
    } catch (invalid: IllegalArgumentException) {
        throw CliBusinessUsageException(invalid.message ?: "Invalid --model-override '$raw'.")
    }
}

private fun parseModelOverridesJson(rawJson: String): List<ProviderModelOverrideRule> {
    val trimmed = rawJson.trim()
    val rules = try {
        if (trimmed.startsWith('{')) {
            listOf(
                decodeCliSettingsDocument(
                    ProviderModelOverrideRule.serializer(),
                    trimmed,
                    "Invalid --model-override-json object.",
                ),
            )
        } else {
            decodeCliSettingsDocument(
                ListSerializer(ProviderModelOverrideRule.serializer()),
                trimmed,
                "Invalid --model-override-json array.",
            )
        }
    } catch (invalid: CliSettingsFormatException) {
        throw CliBusinessUsageException(invalid.message ?: "Invalid --model-override-json.")
    }
    try {
        validateModelOverrideRules(rules)
    } catch (invalid: IllegalArgumentException) {
        throw CliBusinessUsageException(invalid.message ?: "Invalid --model-override-json rules.")
    }
    return rules
}
