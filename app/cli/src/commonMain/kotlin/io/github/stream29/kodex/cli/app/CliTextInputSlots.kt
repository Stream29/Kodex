package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.LocalCliCommandId

internal sealed interface CliTextInlineSource {
    /** Accepts only `--file` or `--stdin` (no inline text option or operand). */
    data object None : CliTextInlineSource

    /** Accepts an inline option such as `--message`, `--query`, `--json`, `--api-key`, or `--script`. */
    data class Option(val name: String) : CliTextInlineSource

    /** Accepts a positional operand at zero-based [index] (e.g. `SCRIPT` at 0, `CHARS` at 1). */
    data class Positional(val index: Int, val operandName: String) : CliTextInlineSource
}

internal enum class CliTextSlotNormalization {
    /** Keep strict UTF-8 text verbatim without trimming ordinary text or JSON. */
    PreserveExact,

    /** Trim surrounding whitespace and reject blank keys, matching existing `llm` consumers. */
    TrimProviderSecret,

    /** Strip at most one trailing CRLF or LF for local password inputs. */
    StripSingleTrailingLineBreak,
}

internal sealed interface CliTextSlotRequirement {
    /** Exactly one text-slot source must be provided. */
    data object Required : CliTextSlotRequirement

    /** Zero or one text-slot source may be provided. */
    data object Optional : CliTextSlotRequirement

    /** Required unless at least one of [flags] is set (e.g. `agent sql --schema`, `script write --eof`). */
    data class RequiredUnlessFlags(val flags: Set<String>) : CliTextSlotRequirement

    /** Required unless at least one of [options] is provided (e.g. `search --query`). */
    data class RequiredUnlessOptions(val options: Set<String>) : CliTextSlotRequirement
}

internal data class CliTextInputSlotSpec(
    val label: String,
    val inlineSource: CliTextInlineSource,
    val limitBytes: Int,
    val secret: Boolean,
    val isJson: Boolean = false,
    val normalization: CliTextSlotNormalization = CliTextSlotNormalization.PreserveExact,
    val requirement: CliTextSlotRequirement,
    val mutuallyExclusiveFlags: Set<String> = emptySet(),
    val mutuallyExclusiveOptions: Set<String> = emptySet(),
    val requiredPrereqOptionsWhenFileOrStdin: Set<String> = emptySet(),
    val fileIsLocalRegularFile: Boolean = false,
) {
    val sourceLabels: List<String>
        get() = buildList {
            when (val inline = inlineSource) {
                CliTextInlineSource.None -> Unit
                is CliTextInlineSource.Option -> add(inline.name)
                is CliTextInlineSource.Positional -> add(inline.operandName)
            }
            add("--file")
            add("--stdin")
        }
}

/**
 * Single 0.23.5 catalog of CLI commands that accept a text input slot (`--stdin` / `--file` / inline):
 * - 19 remote static leaves (aligned with CLI17 `llm` and Script R1 `script`; excludes `agent commit` and `image`)
 * - Dynamic MCP tool JSON (`<server> <tool>`)
 * - 2 local password leaves (`config login`, `daemon register`)
 */
internal object CliTextInputCatalog {
    val remoteStaticSlots: Map<CliCommandId, CliTextInputSlotSpec> = mapOf(
        CliCommandId.AgentSpawn to CliTextInputSlotSpec(
            label = "agent spawn",
            inlineSource = CliTextInlineSource.Option("--message"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Optional,
        ),
        CliCommandId.AgentSubmit to CliTextInputSlotSpec(
            label = "agent submit",
            inlineSource = CliTextInlineSource.Option("--message"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.AgentThrow to CliTextInputSlotSpec(
            label = "agent throw",
            inlineSource = CliTextInlineSource.Option("--message"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.AgentSql to CliTextInputSlotSpec(
            label = "agent sql",
            inlineSource = CliTextInlineSource.Option("--query"),
            limitBytes = CliSqlStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.RequiredUnlessFlags(setOf("--schema")),
            mutuallyExclusiveFlags = setOf("--schema"),
        ),
        CliCommandId.SessionSpawn to CliTextInputSlotSpec(
            label = "session spawn",
            inlineSource = CliTextInlineSource.Option("--message"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Optional,
        ),
        CliCommandId.AskCreate to CliTextInputSlotSpec(
            label = "ask create",
            inlineSource = CliTextInlineSource.Option("--json"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            isJson = true,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.AskAnswer to CliTextInputSlotSpec(
            label = "ask answer",
            inlineSource = CliTextInlineSource.Option("--json"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            isJson = true,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.ProviderAddCodexApi to CliTextInputSlotSpec(
            label = "llm add-codex-api",
            inlineSource = CliTextInlineSource.Option("--api-key"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = true,
            normalization = CliTextSlotNormalization.TrimProviderSecret,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.ProviderAddDeepSeekResponses to CliTextInputSlotSpec(
            label = "llm add-deepseek-responses",
            inlineSource = CliTextInlineSource.None,
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = true,
            normalization = CliTextSlotNormalization.TrimProviderSecret,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.ProviderAddGeminiInteractions to CliTextInputSlotSpec(
            label = "llm add-gemini-interactions",
            inlineSource = CliTextInlineSource.None,
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = true,
            normalization = CliTextSlotNormalization.TrimProviderSecret,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.ProviderUpdate to CliTextInputSlotSpec(
            label = "llm update",
            inlineSource = CliTextInlineSource.Option("--api-key"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = true,
            normalization = CliTextSlotNormalization.TrimProviderSecret,
            requirement = CliTextSlotRequirement.Optional,
        ),
        CliCommandId.ScheduleCreate to CliTextInputSlotSpec(
            label = "schedule create",
            inlineSource = CliTextInlineSource.Option("--message"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.ScheduleUpdate to CliTextInputSlotSpec(
            label = "schedule update",
            inlineSource = CliTextInlineSource.Option("--message"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Optional,
        ),
        CliCommandId.Search to CliTextInputSlotSpec(
            label = "search",
            inlineSource = CliTextInlineSource.Option("--json"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            isJson = true,
            requirement = CliTextSlotRequirement.RequiredUnlessOptions(setOf("--query")),
            mutuallyExclusiveOptions = setOf("--query", "--domain", "--recency"),
        ),
        CliCommandId.SettingsSet to CliTextInputSlotSpec(
            label = "settings set",
            inlineSource = CliTextInlineSource.Option("--json"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            isJson = true,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.ScriptAdd to CliTextInputSlotSpec(
            label = "script add",
            inlineSource = CliTextInlineSource.Option("--script"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.ScriptUpdate to CliTextInputSlotSpec(
            label = "script update",
            inlineSource = CliTextInlineSource.Option("--script"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Optional,
        ),
        CliCommandId.ScriptSpawn to CliTextInputSlotSpec(
            label = "script spawn",
            inlineSource = CliTextInlineSource.Positional(index = 0, operandName = "SCRIPT"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.Required,
        ),
        CliCommandId.ScriptWrite to CliTextInputSlotSpec(
            label = "script write",
            inlineSource = CliTextInlineSource.Positional(index = 1, operandName = "CHARS"),
            limitBytes = CliDefaultTextStdinLimitBytes,
            secret = false,
            requirement = CliTextSlotRequirement.RequiredUnlessFlags(setOf("--eof")),
        ),
    )

    val dynamicMcpJsonSlot: CliTextInputSlotSpec = CliTextInputSlotSpec(
        label = "mcp tool",
        inlineSource = CliTextInlineSource.Option("--json"),
        limitBytes = CliDefaultTextStdinLimitBytes,
        secret = false,
        isJson = true,
        requirement = CliTextSlotRequirement.Optional,
    )

    val localPasswordSlots: Map<LocalCliCommandId, CliTextInputSlotSpec> = mapOf(
        LocalCliCommandId.ConfigLogin to localPasswordSlotSpec("config login"),
        LocalCliCommandId.DaemonRegister to localPasswordSlotSpec("daemon register"),
    )

    fun remoteStaticSlot(commandId: CliCommandId): CliTextInputSlotSpec? = remoteStaticSlots[commandId]

    fun localPasswordSlot(commandId: LocalCliCommandId): CliTextInputSlotSpec? = localPasswordSlots[commandId]
}

private fun localPasswordSlotSpec(label: String): CliTextInputSlotSpec = CliTextInputSlotSpec(
    label = label,
    inlineSource = CliTextInlineSource.None,
    limitBytes = CliLocalPasswordStdinLimitBytes,
    secret = true,
    normalization = CliTextSlotNormalization.StripSingleTrailingLineBreak,
    requirement = CliTextSlotRequirement.Optional,
    mutuallyExclusiveFlags = setOf("--password"),
    mutuallyExclusiveOptions = setOf("--token"),
    requiredPrereqOptionsWhenFileOrStdin = setOf("--login"),
    fileIsLocalRegularFile = true,
)

/**
 * Post-parse syntax view for text-slot selection and parameter injection.
 * Operates strictly on Clikt-parsed arguments rather than raw `argv`, so literal `"--stdin"`
 * option values, help invocations, or `"-"` operands never trigger fd 0 reads.
 */
internal class CliTextSlotArguments(
    val positionals: List<String> = emptyList(),
    private val options: Map<String, List<String>> = emptyMap(),
    private val flags: Set<String> = emptySet(),
) {
    fun option(name: String): String? = options[name]?.singleOrNull()
    fun values(name: String): List<String> = options[name].orEmpty()
    fun hasValueOption(name: String): Boolean = !options[name].isNullOrEmpty()
    fun hasFlag(name: String): Boolean = name in flags || !options[name].isNullOrEmpty()
}

internal fun LocalCliArguments.toLoginTextSlotArguments(): CliTextSlotArguments =
    CliTextSlotArguments(
        positionals = emptyList(),
        options = buildMap {
            option("--file")?.let { put("--file", listOf(it)) }
            option("--login")?.let { put("--login", listOf(it)) }
            option("--token")?.let { put("--token", listOf(it)) }
        },
        flags = buildSet {
            if (flag("--password")) add("--password")
            if (flag("--stdin")) add("--stdin")
        },
    )

internal sealed interface CliTextSlotSelection {
    data object Absent : CliTextSlotSelection

    data class Inline(val text: String) : CliTextSlotSelection {
        override fun toString(): String = "Inline(<redacted>)"
    }

    data class File(val rawPath: String) : CliTextSlotSelection

    data class Stdin(
        val limitBytes: Int,
        val secret: Boolean,
    ) : CliTextSlotSelection
}

/**
 * Resolved text-slot payload for business DTO construction or argument injection.
 * Inline text and `--stdin` text converge to the same [InlineText] value with no `stdin`/`tty`
 * source tag; remote `--file` stays an unevaluated [RemoteFileRef] for backend VFS resolution.
 */
internal sealed interface CliResolvedTextSlot {
    data object Absent : CliResolvedTextSlot

    data class InlineText(val text: String) : CliResolvedTextSlot {
        override fun toString(): String = "InlineText(<redacted>)"
    }

    data class RemoteFileRef(val rawPath: String) : CliResolvedTextSlot

    val inlineTextOrNull: String?
        get() = (this as? InlineText)?.text

    val remoteFilePathOrNull: String?
        get() = (this as? RemoteFileRef)?.rawPath
}

internal data class CliResolvedRemoteTextInput(
    val spec: CliTextInputSlotSpec,
    val slot: CliResolvedTextSlot,
    val stdinConsumed: Boolean,
) {
    /** Once fd 0 has been consumed, protocol-mismatch re-entry is forbidden (R5 L151). */
    val allowPostReadReentry: Boolean
        get() = !stdinConsumed

    override fun toString(): String =
        "CliResolvedRemoteTextInput(label=${spec.label}, slot=$slot, stdinConsumed=$stdinConsumed)"
}

/**
 * Parameter-injection view over parsed arguments after resolving a remote text slot.
 * Exposes `--stdin` text through the same inline accessor (`inlineText`, option, or positional)
 * without mutating process `argv`, environment variables, replay files, or diagnostics.
 */
internal class CliInjectedTextSlotArguments private constructor(
    val spec: CliTextInputSlotSpec,
    private val base: CliTextSlotArguments,
    val resolvedSlot: CliResolvedTextSlot,
    val stdinConsumed: Boolean,
    val positionals: List<String>,
) {
    val allowPostReadReentry: Boolean
        get() = !stdinConsumed

    val inlineText: String?
        get() = resolvedSlot.inlineTextOrNull

    val remoteFilePath: String?
        get() = resolvedSlot.remoteFilePathOrNull

    fun positional(index: Int): String? = positionals.getOrNull(index)

    fun option(name: String): String? = when {
        name == "--file" -> remoteFilePath
        spec.inlineSource is CliTextInlineSource.Option && name == spec.inlineSource.name -> inlineText
        else -> base.option(name)
    }

    fun values(name: String): List<String> = when {
        name == "--file" -> listOfNotNull(remoteFilePath)
        spec.inlineSource is CliTextInlineSource.Option && name == spec.inlineSource.name -> listOfNotNull(inlineText)
        else -> base.values(name)
    }

    fun hasValueOption(name: String): Boolean = when {
        name == "--file" -> remoteFilePath != null
        spec.inlineSource is CliTextInlineSource.Option && name == spec.inlineSource.name -> inlineText != null
        else -> base.hasValueOption(name)
    }

    fun hasFlag(name: String): Boolean = when {
        name == "--stdin" -> false
        name == "--file" -> remoteFilePath != null
        spec.inlineSource is CliTextInlineSource.Option && name == spec.inlineSource.name -> inlineText != null
        else -> base.hasFlag(name)
    }

    override fun toString(): String =
        "CliInjectedTextSlotArguments(label=${spec.label}, slot=$resolvedSlot, stdinConsumed=$stdinConsumed)"

    companion object {
        fun fromResolved(
            base: CliTextSlotArguments,
            resolved: CliResolvedRemoteTextInput,
        ): CliInjectedTextSlotArguments {
            val spec = resolved.spec
            val slot = resolved.slot
            val injectedPositionals = when (val inline = spec.inlineSource) {
                is CliTextInlineSource.Positional -> {
                    val injected = slot.inlineTextOrNull
                    when {
                        injected == null -> base.positionals
                        inline.index < base.positionals.size ->
                            base.positionals.toMutableList().apply { this[inline.index] = injected }
                        inline.index == base.positionals.size -> base.positionals + injected
                        else -> throw CliStdinUsageException(
                            "Missing required positional arguments before ${inline.operandName}.",
                        )
                    }
                }
                CliTextInlineSource.None, is CliTextInlineSource.Option -> base.positionals
            }
            return CliInjectedTextSlotArguments(
                spec = spec,
                base = base,
                resolvedSlot = slot,
                stdinConsumed = resolved.stdinConsumed,
                positionals = injectedPositionals,
            )
        }
    }
}

/**
 * Validates text-slot source selection without reading fd 0 or touching the filesystem.
 * Literal `"-"` in any inline value or `--file` path stays literal and is never treated as `--stdin`.
 */
internal fun selectCliTextInputSlot(
    spec: CliTextInputSlotSpec,
    arguments: CliTextSlotArguments,
): CliTextSlotSelection {
    val inlineSelection: Pair<String, String>? = when (val inline = spec.inlineSource) {
        CliTextInlineSource.None -> null
        is CliTextInlineSource.Option -> {
            val vals = arguments.values(inline.name)
            if (vals.size > 1) {
                throw CliStdinUsageException("${inline.name} cannot be repeated.")
            }
            vals.singleOrNull()?.let { inline.name to it }
        }
        is CliTextInlineSource.Positional -> {
            arguments.positionals.getOrNull(inline.index)?.let { inline.operandName to it }
        }
    }

    val fileValues = arguments.values("--file")
    if (fileValues.size > 1) {
        throw CliStdinUsageException("--file cannot be repeated.")
    }
    val fileValue = fileValues.singleOrNull()
    if (fileValue != null && fileValue.isBlank()) {
        throw CliStdinUsageException("--file must not be blank.")
    }

    val stdinSelected = arguments.hasFlag("--stdin")

    val selectedCount = (if (inlineSelection != null) 1 else 0) +
        (if (fileValue != null) 1 else 0) +
        (if (stdinSelected) 1 else 0)

    if (selectedCount > 1) {
        throw CliStdinUsageException("${spec.sourceLabels.joinToString(", ")} are mutually exclusive.")
    }

    val chosenLabel = when {
        inlineSelection != null -> inlineSelection.first
        fileValue != null -> "--file"
        stdinSelected -> "--stdin"
        else -> null
    }

    if (chosenLabel != null) {
        for (excludedFlag in spec.mutuallyExclusiveFlags) {
            if (arguments.hasFlag(excludedFlag)) {
                throw CliStdinUsageException("$chosenLabel cannot be combined with $excludedFlag.")
            }
        }
        for (excludedOption in spec.mutuallyExclusiveOptions) {
            if (arguments.hasValueOption(excludedOption)) {
                throw CliStdinUsageException("$chosenLabel cannot be combined with $excludedOption.")
            }
        }
        if (chosenLabel == "--file" || chosenLabel == "--stdin") {
            for (requiredOption in spec.requiredPrereqOptionsWhenFileOrStdin) {
                if (!arguments.hasValueOption(requiredOption) || arguments.values(requiredOption).any(String::isBlank)) {
                    throw CliStdinUsageException("$chosenLabel requires $requiredOption.")
                }
            }
        }
    }

    if (selectedCount == 0) {
        when (val req = spec.requirement) {
            CliTextSlotRequirement.Optional -> return CliTextSlotSelection.Absent
            CliTextSlotRequirement.Required -> {
                throw CliStdinUsageException("Specify exactly one of ${spec.sourceLabels.joinToString(", ")}.")
            }
            is CliTextSlotRequirement.RequiredUnlessFlags -> {
                if (req.flags.any(arguments::hasFlag)) return CliTextSlotSelection.Absent
                val choices = spec.sourceLabels + req.flags.sorted()
                val message = if (spec.mutuallyExclusiveFlags.containsAll(req.flags)) {
                    "Specify exactly one of ${choices.joinToString(", ")}."
                } else {
                    "Specify ${choices.joinToString(", ")}."
                }
                throw CliStdinUsageException(message)
            }
            is CliTextSlotRequirement.RequiredUnlessOptions -> {
                if (req.options.any(arguments::hasValueOption)) return CliTextSlotSelection.Absent
                val choices = req.options.sorted() + spec.sourceLabels
                throw CliStdinUsageException("Specify exactly one of ${choices.joinToString(", ")}.")
            }
        }
    }

    return when {
        inlineSelection != null -> CliTextSlotSelection.Inline(inlineSelection.second)
        fileValue != null -> CliTextSlotSelection.File(fileValue)
        else -> CliTextSlotSelection.Stdin(limitBytes = spec.limitBytes, secret = spec.secret)
    }
}

/**
 * Anonymous business-protocol probe (`GET /healthz`) wrapped in [withLauncherPreflight] to run
 * strictly BEFORE consuming fd 0 for a remote `--stdin` command (R5 L151).
 *
 * Works for both Operator and AgentCli credentials without invoking `AU01 /api/v1/auth/session`.
 * Triggers at most one single-binary update + re-entry while fd 0 is still unread.
 */
internal suspend fun preflightCliRemoteStdinProtocol(
    config: CloudBackendConfig,
    workingDirectory: String?,
    contextHeaders: CliContextHeaders,
    allowInsecureLoopback: Boolean = allowCliLoopback(),
    preflightProtocol: suspend (backendUrl: String, allowInsecureLoopback: Boolean) -> Unit =
        ::preflightCloudBackendProtocol,
) {
    val target = CliReentryPreflightTarget.Credential(
        operationKind = CliReentryOperationKind.RemoteCommand,
        backendUrl = config.backendUrl,
        token = config.token,
        credentialSource = config.credentialSource.toReentryCredentialSource(),
        workingDirectory = workingDirectory,
        contextHeaders = contextHeaders,
    )
    withLauncherPreflight(target) {
        preflightProtocol(config.backendUrl, allowInsecureLoopback)
    }
}

/**
 * Resolves a remote command text slot from validated [arguments].
 * Runs [beforeStdinRead] strictly and exclusively when `--stdin` is selected, before reading fd 0.
 */
internal suspend fun resolveCliRemoteTextInput(
    spec: CliTextInputSlotSpec,
    arguments: CliTextSlotArguments,
    beforeStdinRead: suspend () -> Unit = {},
    readStdin: suspend (limit: Int, secret: Boolean) -> String = ::readCliStdinText,
): CliResolvedRemoteTextInput {
    require(!spec.fileIsLocalRegularFile) {
        "Use resolveCliLocalPasswordOptions for local password command '${spec.label}'."
    }
    val selection = selectCliTextInputSlot(spec, arguments)
    return resolveCliRemoteTextSelection(
        spec = spec,
        selection = selection,
        beforeStdinRead = beforeStdinRead,
        readStdin = readStdin,
    )
}

/**
 * Resolves a networked remote command text slot, automatically running
 * [preflightCliRemoteStdinProtocol] strictly before reading fd 0 only when `--stdin` is selected.
 */
internal suspend fun resolveCliNetworkedRemoteTextInput(
    spec: CliTextInputSlotSpec,
    arguments: CliTextSlotArguments,
    config: CloudBackendConfig,
    workingDirectory: String?,
    contextHeaders: CliContextHeaders,
    allowInsecureLoopback: Boolean = allowCliLoopback(),
    preflightProtocol: suspend (backendUrl: String, allowInsecureLoopback: Boolean) -> Unit =
        ::preflightCloudBackendProtocol,
    readStdin: suspend (limit: Int, secret: Boolean) -> String = ::readCliStdinText,
): CliResolvedRemoteTextInput = resolveCliRemoteTextInput(
    spec = spec,
    arguments = arguments,
    beforeStdinRead = {
        preflightCliRemoteStdinProtocol(
            config = config,
            workingDirectory = workingDirectory,
            contextHeaders = contextHeaders,
            allowInsecureLoopback = allowInsecureLoopback,
            preflightProtocol = preflightProtocol,
        )
    },
    readStdin = readStdin,
)

internal suspend fun resolveCliRemoteTextSelection(
    spec: CliTextInputSlotSpec,
    selection: CliTextSlotSelection,
    beforeStdinRead: suspend () -> Unit = {},
    readStdin: suspend (limit: Int, secret: Boolean) -> String = ::readCliStdinText,
): CliResolvedRemoteTextInput {
    require(!spec.fileIsLocalRegularFile) {
        "Use resolveCliLocalPasswordOptions for local password command '${spec.label}'."
    }
    return when (selection) {
        CliTextSlotSelection.Absent -> CliResolvedRemoteTextInput(
            spec = spec,
            slot = CliResolvedTextSlot.Absent,
            stdinConsumed = false,
        )
        is CliTextSlotSelection.Inline -> CliResolvedRemoteTextInput(
            spec = spec,
            slot = CliResolvedTextSlot.InlineText(normalizeCliTextSlotValue(spec, selection.text)),
            stdinConsumed = false,
        )
        is CliTextSlotSelection.File -> CliResolvedRemoteTextInput(
            spec = spec,
            slot = CliResolvedTextSlot.RemoteFileRef(selection.rawPath),
            stdinConsumed = false,
        )
        is CliTextSlotSelection.Stdin -> {
            beforeStdinRead()
            val raw = readStdin(selection.limitBytes, selection.secret)
            CliResolvedRemoteTextInput(
                spec = spec,
                slot = CliResolvedTextSlot.InlineText(normalizeCliTextSlotValue(spec, raw)),
                stdinConsumed = true,
            )
        }
    }
}

/**
 * Drop-in local password resolver for `config login` and `daemon register` (`CliConfigAndDaemonExecutor`).
 * Supports `--file` (local regular file via [readPasswordFile]) and `--stdin` (64 KiB secret read,
 * stripping at most one trailing CRLF or LF) with mutual exclusivity and `--login` prerequisite checks.
 */
internal suspend fun resolveCliLocalPasswordOptions(
    command: LocalCliCommand,
    readFile: suspend (String) -> String = ::readPasswordFile,
    readStdin: suspend (limit: Int, secret: Boolean) -> String = ::readCliStdinText,
): CliDeviceLoginOptions {
    val spec = CliTextInputCatalog.localPasswordSlot(command.id)
        ?: throw IllegalArgumentException("Not a local password login command: ${command.id}")
    val selection = selectCliTextInputSlot(spec, command.arguments.toLoginTextSlotArguments())
    val filePassword = when (selection) {
        CliTextSlotSelection.Absent -> null
        is CliTextSlotSelection.File -> readFile(selection.rawPath)
        is CliTextSlotSelection.Stdin -> normalizeCliTextSlotValue(spec, readStdin(selection.limitBytes, selection.secret))
        is CliTextSlotSelection.Inline -> error("Local password slot '${spec.label}' does not accept inline text.")
    }
    return CliDeviceLoginOptions(
        password = command.arguments.flag("--password"),
        login = command.arguments.option("--login"),
        filePassword = filePassword,
    )
}

internal fun normalizeCliTextSlotValue(
    spec: CliTextInputSlotSpec,
    rawText: String,
): String = when (spec.normalization) {
    CliTextSlotNormalization.PreserveExact -> rawText
    CliTextSlotNormalization.TrimProviderSecret -> normalizeCliProviderApiKeyText(rawText).also {
        if (it.isEmpty()) throw CliStdinUsageException("API key must not be blank.")
    }
    CliTextSlotNormalization.StripSingleTrailingLineBreak -> stripSingleTrailingLineBreak(rawText)
}
