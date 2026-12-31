package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentcontext.prefix.contract.AcpInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.BuiltInInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.KodexCliInstructions
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContextEstimatedTokensMeterId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.contextTextLastBlockIndex
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.estimateSanitizedTextTokens
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.resolveContextTextBlock
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.resolveContextTextBlockOrNull
import io.github.stream29.kodex.agentstorage.contract.ContextFieldStatus
import io.github.stream29.kodex.agentstorage.contract.ContextInspectionContract
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import io.github.stream29.kodex.agentstorage.contract.ContextTextBody

/**
 * Real compiled client release version generated via `GenerateKodexVersion` + `kodexReleaseVersion`
 * (`version.txt`). Never hardcoded, guessed, or obtained from an extra version RPC.
 */
internal const val ContextInspectionClientVersion: String = GeneratedKodexApplicationVersion

/**
 * One approved fixed local template entry backed directly by the single-source constants in
 * `:agent-core-context-settings` and measured once under [ContextEstimatedTokensMeterId].
 *
 * Represents this client build's fixed public template only—never a historical wire capture,
 * never server-private prompts, and for ACP strictly a candidate append whose host delivery is
 * not inferred.
 */
internal data class ContextLocalTemplateSpec(
    val kind: ContextLocalTemplateKind,
    val title: String,
    val subtitle: String,
    val clientVersion: String,
    val meterId: String,
    val estimatedTokens: Long,
    val candidateAppendOnly: Boolean,
    val disclosureNote: String,
    val text: String,
) {
    init {
        require(clientVersion.isNotBlank()) { "clientVersion must not be blank." }
        require(meterId == ContextEstimatedTokensMeterId) {
            "Unsupported context template meterId: $meterId."
        }
        require(estimatedTokens >= 0L) {
            "estimatedTokens must be non-negative: $estimatedTokens."
        }
    }

    val totalUtf16Length: Int
        get() = text.length

    val lastBlock: Int
        get() = contextTextLastBlockIndex(text.length)

    /**
     * Reads progressive UTF-16 hover block [block] (`4095` first block, `32767` subsequent blocks,
     * surrogate-pair adjusted; explicit `null` selects the last block), returning `null` if [block]
     * is negative or out of bounds.
     */
    fun readHoverBlockOrNull(block: Int?): ContextTextBody.Content? =
        sliceLocalHoverTextOrNull(text, block)

    /**
     * Reads progressive UTF-16 hover block [block], throwing [IllegalArgumentException] if [block]
     * is negative or out of bounds.
     */
    fun readHoverBlock(block: Int?): ContextTextBody.Content =
        sliceLocalHoverText(text, block)

    override fun toString(): String =
        "ContextLocalTemplateSpec(kind=$kind, clientVersion=$clientVersion, " +
            "estimatedTokens=$estimatedTokens, candidateAppendOnly=$candidateAppendOnly, " +
            "textLength=${text.length})"
}

/**
 * Neutral local hover payload for the zero-area `Agent Identity` marker.
 *
 * Uses only the selected tab's [selectedAgentId]; never infers historical role, parent hierarchy,
 * session name, or any private runtime identity fields.
 */
internal data class ContextLocalIdentityHover(
    val selectedAgentId: AgentId,
    val runner: ContextRunnerKind,
    val title: String,
    val selectedAgentLabel: String,
    val candidateAppendOnly: Boolean,
    val disclosureNote: String,
    val bodyText: String,
) {
    val totalUtf16Length: Int
        get() = bodyText.length

    val lastBlock: Int
        get() = contextTextLastBlockIndex(bodyText.length)

    fun readHoverBlockOrNull(block: Int?): ContextTextBody.Content? =
        sliceLocalHoverTextOrNull(bodyText, block)

    fun readHoverBlock(block: Int?): ContextTextBody.Content =
        sliceLocalHoverText(bodyText, block)

    override fun toString(): String =
        "ContextLocalIdentityHover(selectedAgentId=$selectedAgentId, runner=$runner, " +
            "candidateAppendOnly=$candidateAppendOnly, textLength=${bodyText.length})"
}

/** Structural prefix slots matching the existing built-in (`renderBuiltIn`) and ACP (`renderAcp`) prefix shapes. */
internal sealed interface ContextLocalPrefixSlot {
    data object SavedInstructions : ContextLocalPrefixSlot
    data class LocalTemplate(val template: ContextLocalTemplateKind) : ContextLocalPrefixSlot
    data object AgentIdentity : ContextLocalPrefixSlot
    data object DynamicSources : ContextLocalPrefixSlot
    data object SavedWorkingDirectory : ContextLocalPrefixSlot
}

/**
 * Complete local prefix shape, pre-measured template weights, client version, and dynamic-source
 * scope disclosure for [runner].
 *
 * Never injects dynamic workspace instructions, skills, interpreters, session names, dates, or
 * private identity details.
 */
internal data class ContextLocalPrefixShape(
    val runner: ContextRunnerKind,
    val clientVersion: String,
    val meterId: String,
    val candidateAppendOnly: Boolean,
    val templates: ContextLocalTemplateWeights,
    val cliTemplate: ContextLocalTemplateSpec,
    val runtimeTemplate: ContextLocalTemplateSpec,
    val slots: List<ContextLocalPrefixSlot>,
    val dynamicSourcesScopeNote: String,
) {
    init {
        require(clientVersion.isNotBlank()) { "clientVersion must not be blank." }
        require(meterId == ContextEstimatedTokensMeterId) {
            "Unsupported context prefix meterId: $meterId."
        }
    }

    override fun toString(): String =
        "ContextLocalPrefixShape(runner=$runner, clientVersion=$clientVersion, " +
            "candidateAppendOnly=$candidateAppendOnly, slots=${slots.size})"
}

/** Unified local hover payload for `LocalTemplate` and `AgentIdentity` entries on the axis. */
internal data class ContextLocalHoverContent(
    val title: String,
    val subtitle: String,
    val clientVersion: String?,
    val candidateAppendOnly: Boolean,
    val disclosureNote: String,
    val body: ContextTextBody.Content,
) {
    override fun toString(): String =
        "ContextLocalHoverContent(title=$title, clientVersion=$clientVersion, " +
            "candidateAppendOnly=$candidateAppendOnly, body=$body)"
}

/** Selects the approved fixed runtime template kind corresponding to [runner]. */
internal fun contextLocalRuntimeTemplateKind(runner: ContextRunnerKind): ContextLocalTemplateKind =
    when (runner) {
        ContextRunnerKind.Responses,
        ContextRunnerKind.GeminiInteractions,
        -> ContextLocalTemplateKind.BuiltInRuntime
        ContextRunnerKind.Acp -> ContextLocalTemplateKind.AcpRuntime
    }

/** Returns the exact single-source approved template text from `:agent-core-context-settings`. */
internal fun contextLocalTemplateText(kind: ContextLocalTemplateKind): String =
    when (kind) {
        ContextLocalTemplateKind.KodexCli -> KodexCliInstructions
        ContextLocalTemplateKind.BuiltInRuntime -> BuiltInInstructions
        ContextLocalTemplateKind.AcpRuntime -> AcpInstructions
    }

/**
 * Returns the lightweight `Estimated tokens` count for [kind] under [meterId], or `null` when
 * [meterId] does not match [ContextInspectionContract.MeterId].
 */
internal fun contextLocalTemplateEstimatedTokens(
    kind: ContextLocalTemplateKind,
    meterId: String = ContextInspectionContract.MeterId,
): Long? {
    if (meterId != ContextEstimatedTokensMeterId) return null
    return when (kind) {
        ContextLocalTemplateKind.KodexCli -> ContextLocalTemplateCache.cliEstimatedTokens
        ContextLocalTemplateKind.BuiltInRuntime -> ContextLocalTemplateCache.builtInRuntimeEstimatedTokens
        ContextLocalTemplateKind.AcpRuntime -> ContextLocalTemplateCache.acpRuntimeEstimatedTokens
    }
}

/**
 * Returns pre-measured [ContextLocalTemplateWeights] ready to pass into `buildContextAxisModel`,
 * or `null` when [meterId] does not match [ContextInspectionContract.MeterId].
 */
internal fun contextLocalTemplateWeights(
    runner: ContextRunnerKind,
    meterId: String = ContextInspectionContract.MeterId,
): ContextLocalTemplateWeights? {
    if (meterId != ContextEstimatedTokensMeterId) return null
    return when (runner) {
        ContextRunnerKind.Responses,
        ContextRunnerKind.GeminiInteractions,
        -> ContextLocalTemplateCache.builtInWeights
        ContextRunnerKind.Acp -> ContextLocalTemplateCache.acpWeights
    }
}

/**
 * Returns the local template specification (single-source text, real client version, lightweight
 * measurement, and honest disclosure note) for [kind] under [runner].
 */
internal fun contextLocalTemplate(
    kind: ContextLocalTemplateKind,
    runner: ContextRunnerKind = defaultRunnerForTemplate(kind),
): ContextLocalTemplateSpec = when (kind) {
    ContextLocalTemplateKind.KodexCli ->
        if (runner == ContextRunnerKind.Acp) {
            ContextLocalTemplateCache.acpCliTemplate
        } else {
            ContextLocalTemplateCache.builtInCliTemplate
        }
    ContextLocalTemplateKind.BuiltInRuntime -> {
        require(runner != ContextRunnerKind.Acp) {
            "BuiltInRuntime template is not valid for ACP runner."
        }
        ContextLocalTemplateCache.builtInRuntimeTemplate
    }
    ContextLocalTemplateKind.AcpRuntime -> {
        require(runner == ContextRunnerKind.Acp) {
            "AcpRuntime template requires ACP runner, got $runner."
        }
        ContextLocalTemplateCache.acpRuntimeTemplate
    }
}

/**
 * Returns the existing ordered prefix shape, template specs, weights, and dynamic-source scope
 * explanation for [runner] (optionally reflecting absent saved-setting fields in [savedPrefix]).
 *
 * - Built-in (`Responses`, `GeminiInteractions`): Saved Instructions (when non-absent) ->
 *   `KodexCli` -> `BuiltInRuntime` -> `AgentIdentity` -> `DynamicSources` -> Saved Working
 *   Directory (when non-absent).
 * - ACP (`Acp`): `KodexCli` -> `AcpRuntime` -> `AgentIdentity` -> `DynamicSources` (candidate
 *   append only; Saved Instructions and Working Directory are always omitted).
 */
internal fun contextLocalPrefixShape(
    runner: ContextRunnerKind,
    savedPrefix: ContextSavedPrefix? = null,
): ContextLocalPrefixShape {
    if (savedPrefix != null) {
        require(savedPrefix.runner == runner) {
            "savedPrefix.runner (${savedPrefix.runner}) does not match runner ($runner)."
        }
    }
    val isAcp = runner == ContextRunnerKind.Acp
    val cliTemplate = contextLocalTemplate(ContextLocalTemplateKind.KodexCli, runner)
    val runtimeTemplate = contextLocalTemplate(contextLocalRuntimeTemplateKind(runner), runner)
    val weights = if (isAcp) {
        ContextLocalTemplateCache.acpWeights
    } else {
        ContextLocalTemplateCache.builtInWeights
    }
    val slots = buildList(6) {
        if (!isAcp && (savedPrefix == null || savedPrefix.instructions != ContextFieldStatus.Absent)) {
            add(ContextLocalPrefixSlot.SavedInstructions)
        }
        add(ContextLocalPrefixSlot.LocalTemplate(ContextLocalTemplateKind.KodexCli))
        add(ContextLocalPrefixSlot.LocalTemplate(runtimeTemplate.kind))
        add(ContextLocalPrefixSlot.AgentIdentity)
        add(ContextLocalPrefixSlot.DynamicSources)
        if (!isAcp && (savedPrefix == null || savedPrefix.cwd != ContextFieldStatus.Absent)) {
            add(ContextLocalPrefixSlot.SavedWorkingDirectory)
        }
    }
    return ContextLocalPrefixShape(
        runner = runner,
        clientVersion = ContextInspectionClientVersion,
        meterId = ContextEstimatedTokensMeterId,
        candidateAppendOnly = isAcp,
        templates = weights,
        cliTemplate = cliTemplate,
        runtimeTemplate = runtimeTemplate,
        slots = slots,
        dynamicSourcesScopeNote = if (isAcp) AcpDynamicSourcesScopeNote else BuiltInDynamicSourcesScopeNote,
    )
}

/**
 * Builds the neutral local hover payload for the zero-area `Agent Identity` marker using only the
 * selected tab's [selectedAgentId]. Never infers historical role, ancestry, or session name.
 */
internal fun contextAgentIdentityHover(
    selectedAgentId: AgentId,
    runner: ContextRunnerKind,
): ContextLocalIdentityHover {
    val isAcp = runner == ContextRunnerKind.Acp
    val selectedLabel = "Agent #$selectedAgentId"
    val disclosureNote = if (isAcp) {
        "Candidate ACP identity marker only (0 estimated tokens). Host delivery, historical role, parent hierarchy, and session name are not inferred."
    } else {
        "Target identity marker only (0 estimated tokens). Historical role, parent hierarchy, session name, and runtime environment metadata are not inferred from history."
    }
    return ContextLocalIdentityHover(
        selectedAgentId = selectedAgentId,
        runner = runner,
        title = "Agent Identity",
        selectedAgentLabel = selectedLabel,
        candidateAppendOnly = isAcp,
        disclosureNote = disclosureNote,
        bodyText = "Selected target: $selectedLabel\n$disclosureNote",
    )
}

/**
 * Direct progressive UTF-16 block reader for local template [kind], returning `null` when [block]
 * is negative or out of bounds.
 */
internal fun readLocalTemplateHoverBodyOrNull(
    kind: ContextLocalTemplateKind,
    block: Int?,
): ContextTextBody.Content? = sliceLocalHoverTextOrNull(contextLocalTemplateText(kind), block)

/**
 * Resolves a local hover block for [ContextAxisEntryKey.LocalTemplate] or
 * [ContextAxisEntryKey.AgentIdentity] without touching A68 or A73 domains.
 *
 * Returns `null` for non-local keys (`SavedSetting`, `CurrentSource`, `HistoryItem`), runner-mismatched
 * template keys, or out-of-bounds [block] indices.
 */
internal fun resolveContextLocalHoverOrNull(
    key: ContextAxisEntryKey,
    runner: ContextRunnerKind,
    selectedAgentId: AgentId,
    block: Int?,
): ContextLocalHoverContent? = when (key) {
    is ContextAxisEntryKey.LocalTemplate -> {
        val validForRunner = when (key.template) {
            ContextLocalTemplateKind.KodexCli -> true
            ContextLocalTemplateKind.BuiltInRuntime -> runner != ContextRunnerKind.Acp
            ContextLocalTemplateKind.AcpRuntime -> runner == ContextRunnerKind.Acp
        }
        if (!validForRunner) {
            null
        } else {
            val spec = contextLocalTemplate(key.template, runner)
            val body = spec.readHoverBlockOrNull(block) ?: return null
            ContextLocalHoverContent(
                title = spec.title,
                subtitle = spec.subtitle,
                clientVersion = spec.clientVersion,
                candidateAppendOnly = spec.candidateAppendOnly,
                disclosureNote = spec.disclosureNote,
                body = body,
            )
        }
    }
    ContextAxisEntryKey.AgentIdentity -> {
        val identity = contextAgentIdentityHover(selectedAgentId, runner)
        val body = identity.readHoverBlockOrNull(block) ?: return null
        ContextLocalHoverContent(
            title = identity.title,
            subtitle = identity.selectedAgentLabel,
            clientVersion = null,
            candidateAppendOnly = identity.candidateAppendOnly,
            disclosureNote = identity.disclosureNote,
            body = body,
        )
    }
    is ContextAxisEntryKey.SavedSetting,
    is ContextAxisEntryKey.CurrentSource,
    is ContextAxisEntryKey.HistoryItem,
    -> null
}

private fun defaultRunnerForTemplate(kind: ContextLocalTemplateKind): ContextRunnerKind =
    when (kind) {
        ContextLocalTemplateKind.KodexCli,
        ContextLocalTemplateKind.BuiltInRuntime,
        -> ContextRunnerKind.Responses
        ContextLocalTemplateKind.AcpRuntime -> ContextRunnerKind.Acp
    }

private fun sliceLocalHoverTextOrNull(text: String, block: Int?): ContextTextBody.Content? {
    val range = resolveContextTextBlockOrNull(text, block) ?: return null
    return ContextTextBody.Content(
        block = range.block,
        start = range.start,
        total = range.total,
        text = text.substring(range.start, range.endExclusive),
    )
}

private fun sliceLocalHoverText(text: String, block: Int?): ContextTextBody.Content {
    val range = resolveContextTextBlock(text, block)
    return ContextTextBody.Content(
        block = range.block,
        start = range.start,
        total = range.total,
        text = text.substring(range.start, range.endExclusive),
    )
}

private object ContextLocalTemplateCache {
    val cliEstimatedTokens: Long = estimateSanitizedTextTokens(KodexCliInstructions)
    val builtInRuntimeEstimatedTokens: Long = estimateSanitizedTextTokens(BuiltInInstructions)
    val acpRuntimeEstimatedTokens: Long = estimateSanitizedTextTokens(AcpInstructions)

    val builtInWeights: ContextLocalTemplateWeights = ContextLocalTemplateWeights(
        cliEstimatedTokens = cliEstimatedTokens,
        runtimeEstimatedTokens = builtInRuntimeEstimatedTokens,
    )

    val acpWeights: ContextLocalTemplateWeights = ContextLocalTemplateWeights(
        cliEstimatedTokens = cliEstimatedTokens,
        runtimeEstimatedTokens = acpRuntimeEstimatedTokens,
    )

    val builtInCliTemplate: ContextLocalTemplateSpec = ContextLocalTemplateSpec(
        kind = ContextLocalTemplateKind.KodexCli,
        title = "Kodex CLI",
        subtitle = "Client v$ContextInspectionClientVersion · Fixed CLI instructions",
        clientVersion = ContextInspectionClientVersion,
        meterId = ContextEstimatedTokensMeterId,
        estimatedTokens = cliEstimatedTokens,
        candidateAppendOnly = false,
        disclosureNote = "Local client template (v$ContextInspectionClientVersion). Fixed public CLI instructions; not a historical wire capture.",
        text = KodexCliInstructions,
    )

    val acpCliTemplate: ContextLocalTemplateSpec = ContextLocalTemplateSpec(
        kind = ContextLocalTemplateKind.KodexCli,
        title = "Kodex CLI",
        subtitle = "Client v$ContextInspectionClientVersion · Candidate ACP CLI append",
        clientVersion = ContextInspectionClientVersion,
        meterId = ContextEstimatedTokensMeterId,
        estimatedTokens = cliEstimatedTokens,
        candidateAppendOnly = true,
        disclosureNote = "Local client template (v$ContextInspectionClientVersion). Candidate ACP append only; host delivery is not inferred.",
        text = KodexCliInstructions,
    )

    val builtInRuntimeTemplate: ContextLocalTemplateSpec = ContextLocalTemplateSpec(
        kind = ContextLocalTemplateKind.BuiltInRuntime,
        title = "Runtime",
        subtitle = "Client v$ContextInspectionClientVersion · Built-in runtime instructions",
        clientVersion = ContextInspectionClientVersion,
        meterId = ContextEstimatedTokensMeterId,
        estimatedTokens = builtInRuntimeEstimatedTokens,
        candidateAppendOnly = false,
        disclosureNote = "Local client template (v$ContextInspectionClientVersion). Fixed public built-in runtime instructions; not a historical wire capture.",
        text = BuiltInInstructions,
    )

    val acpRuntimeTemplate: ContextLocalTemplateSpec = ContextLocalTemplateSpec(
        kind = ContextLocalTemplateKind.AcpRuntime,
        title = "Runtime",
        subtitle = "Client v$ContextInspectionClientVersion · Candidate ACP runtime append",
        clientVersion = ContextInspectionClientVersion,
        meterId = ContextEstimatedTokensMeterId,
        estimatedTokens = acpRuntimeEstimatedTokens,
        candidateAppendOnly = true,
        disclosureNote = "Local client template (v$ContextInspectionClientVersion). Candidate ACP runtime append only; host delivery is not inferred.",
        text = AcpInstructions,
    )
}

private const val BuiltInDynamicSourcesScopeNote: String =
    "Runtime Skills, AGENTS.md files, environment display names, interpreters, session name, and date/timezone are not persisted in history. Use Read current sources to inspect currently authorized workspace sources without treating them as historical evidence."

private const val AcpDynamicSourcesScopeNote: String =
    "Host-loaded AGENTS.md, Skills, and host prompts are not recorded or inferred; Saved Instructions and Working Directory are absent for ACP. Use Read current sources to inspect provable remote custom roots only."
