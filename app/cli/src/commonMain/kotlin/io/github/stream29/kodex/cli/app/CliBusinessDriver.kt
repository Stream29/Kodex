package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessDecimal
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.cli.contract.CliArguments
import io.github.stream29.kodex.cli.contract.CliCommand
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.CliOperationRejected
import io.github.stream29.kodex.cli.contract.CliParseOptions
import io.github.stream29.kodex.cli.contract.CliParseResult
import io.github.stream29.kodex.cli.contract.CliRenderedOutput
import io.github.stream29.kodex.cli.contract.DynamicMcpCommand
import io.github.stream29.kodex.cli.contract.cliOperationErrorCode
import io.github.stream29.kodex.cli.contract.cliOperationFailureOutput
import io.github.stream29.kodex.cli.contract.toCliOperationOutcome
import io.github.stream29.kodex.cli.contract.toCliResultKind
import io.github.stream29.kodex.cli.contract.withFinalNewline
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliCommandOutputMode
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessRejectionDetail
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.CallerHint
import io.github.stream29.kodex.rpc.models.CurrentSubjectReceipt
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Post-parse command usage error (exit code 2, raw stderr), matching server `CliUsageException`
 * without leaking stdin or secret contents.
 */
internal class CliBusinessUsageException(message: String) : IllegalArgumentException(message)

/** Output contract returned by every migrated native CLI domain leaf. */
internal sealed interface CliBusinessOutput {
    /** Single rendered operation envelope or raw text output. */
    data class Rendered(val output: CliRenderedOutput) : CliBusinessOutput

    /** Streaming leaf that already emitted incremental output through [CliBusinessLeafContext]. */
    data class Streamed(val exitCode: Int) : CliBusinessOutput
}

internal fun interface CliBusinessLeafHandler {
    suspend fun execute(
        context: CliBusinessLeafContext,
        arguments: CliArguments,
    ): CliBusinessOutput
}

internal interface CliBusinessDynamicMcpHandler {
    suspend fun help(
        context: CliBusinessLeafContext,
        command: CliCommand.DynamicMcp,
    ): CliBusinessOutput

    suspend fun execute(
        context: CliBusinessLeafContext,
        command: CliCommand.DynamicMcp,
        arguments: CliArguments,
    ): CliBusinessOutput
}

internal class CliBusinessLeafRegistry(
    private val staticHandlers: Map<CliCommandId, CliBusinessLeafHandler>,
    private val dynamicMcpHandler: CliBusinessDynamicMcpHandler? = null,
) {
    fun handlerFor(id: CliCommandId): CliBusinessLeafHandler? = staticHandlers[id]
    val registeredCommandIds: Set<CliCommandId> get() = staticHandlers.keys
    val missingCommandIds: List<CliCommandId>
        get() = CliCommandId.entries.filter { it !in staticHandlers }
    val dynamicMcp: CliBusinessDynamicMcpHandler? get() = dynamicMcpHandler
}

internal class CliBusinessLeafRegistryBuilder {
    private val staticHandlers = linkedMapOf<CliCommandId, CliBusinessLeafHandler>()
    private var dynamicMcpHandler: CliBusinessDynamicMcpHandler? = null

    fun command(id: CliCommandId, handler: CliBusinessLeafHandler) {
        check(id !in staticHandlers) { "Duplicate native CLI business handler for ${id.name}." }
        staticHandlers[id] = handler
    }

    fun dynamicMcp(handler: CliBusinessDynamicMcpHandler) {
        check(dynamicMcpHandler == null) { "Duplicate native CLI dynamic MCP handler." }
        dynamicMcpHandler = handler
    }

    fun build(): CliBusinessLeafRegistry = CliBusinessLeafRegistry(
        staticHandlers = staticHandlers.toMap(),
        dynamicMcpHandler = dynamicMcpHandler,
    )

    fun buildComplete(): CliBusinessLeafRegistry = build().also { registry ->
        val missing = registry.missingCommandIds
        check(missing.isEmpty()) {
            "Incomplete native CLI business registry; missing commands: ${missing.joinToString { it.name }}"
        }
        check(registry.dynamicMcp != null) {
            "Incomplete native CLI business registry; missing dynamic MCP handler."
        }
    }
}

/**
 * Per-invocation business context shared by all native CLI domain leaves.
 *
 * - Uses one short-lived [BusinessHttpClient] without starting a workspace, ViewModel, or
 *   persistent subscription.
 * - Preserves caller identity hints (`KODEX_AGENT_ID`, `KODEX_INVOCATION_ID`) and process `cwd`.
 * - Lazily resolves `X-Kodex-Expected-Subject` via `G150` (`currentSubject`) only when a leaf
 *   requests [subjectGlobal], keeping the binding strictly in memory and never logging it.
 * - Enforces single fd 0 consumption and forbids post-read / post-write / post-stream 426 re-entry.
 */
internal class CliBusinessLeafContext(
    val config: CloudBackendConfig,
    val protocolVersion: String,
    val allowInsecureLoopback: Boolean,
    val workingDirectory: String?,
    val contextHeaders: CliContextHeaders,
    val httpClient: BusinessHttpClient,
    initialPhase: String,
    private val readStdinFn: suspend (limit: Int, secret: Boolean) -> String = ::readCliStdinText,
    private val preflightProtocolFn: suspend (backendUrl: String, allowInsecureLoopback: Boolean) -> Unit =
        ::preflightCloudBackendProtocol,
    private val outputWriter: (text: String, error: Boolean) -> Boolean,
) {
    val global: GlobalBusiness = httpGlobalBusiness(httpClient)
    val agent: AgentBusiness = httpAgentBusiness(httpClient)

    var operationPhase: String = initialPhase
    var activeAgentId: AgentId? = null
    var activeRootAgentId: AgentId? = null
    var activeParentAgentId: AgentId? = null

    val callerAgentIdOrNull: AgentId? =
        contextHeaders.agentId?.trim()?.takeIf(String::isNotEmpty)
            ?.let(BusinessDecimal::intOrNull)
            ?.takeIf { it >= 0 }
            ?.let(::AgentId)

    val callerInvocationIdOrNull: String? =
        contextHeaders.invocationId?.trim()?.takeIf(String::isNotEmpty)

    val callerHintOrNull: CallerHint? =
        if (callerAgentIdOrNull != null || callerInvocationIdOrNull != null) {
            CallerHint(agentId = callerAgentIdOrNull, invocationId = callerInvocationIdOrNull)
        } else {
            null
        }

    private var cachedSubjectReceipt: CurrentSubjectReceipt? = null
    private var cachedSubjectGlobal: GlobalBusiness? = null

    var stdinConsumed: Boolean = false
        private set

    var writeOrStreamStarted: Boolean = false
        private set

    /** True only while neither fd 0 nor any non-replayable side effect/stream has started. */
    val canReenterOnUpgradeRequired: Boolean
        get() = !stdinConsumed && !writeOrStreamStarted

    fun markWriteOrStreamStarted() {
        writeOrStreamStarted = true
    }

    /**
     * Resolves a subject-bound [GlobalBusiness] on demand for settings/hook routes (`G132–G138`,
     * `G147–G149`), fetching `G150` (`currentSubject`) at most once in memory for this invocation.
     */
    suspend fun subjectGlobal(): GlobalBusiness {
        cachedSubjectGlobal?.let { return it }
        val receipt = cachedSubjectReceipt ?: global.currentSubject().also { cachedSubjectReceipt = it }
        return httpGlobalBusiness(httpClient, receipt).also { cachedSubjectGlobal = it }
    }

    fun remoteFileRef(rawPath: String, environment: String? = null): RemoteFileRef = RemoteFileRef(
        path = rawPath,
        environment = environment,
        callerCwd = workingDirectory?.takeIf(String::isNotBlank),
    )

    suspend fun resolveTextSlotForCommand(
        commandId: CliCommandId,
        arguments: CliArguments,
    ): CliResolvedRemoteTextInput {
        val spec = CliTextInputCatalog.remoteStaticSlot(commandId)
            ?: error("Command ${commandId.name} does not declare a remote text input slot.")
        return resolveTextSlot(spec, arguments)
    }

    suspend fun resolveDynamicMcpJsonSlot(arguments: CliArguments): CliResolvedRemoteTextInput =
        resolveTextSlot(CliTextInputCatalog.dynamicMcpJsonSlot, arguments)

    /**
     * Resolves the validated text input slot once.
     *
     * Runs `GET /healthz` + [withLauncherPreflight] strictly before touching fd 0 ONLY when
     * `--stdin` is selected, then marks [stdinConsumed] before reading fd 0 so post-read 426
     * re-entry is permanently disabled.
     */
    suspend fun resolveTextSlot(
        spec: CliTextInputSlotSpec,
        arguments: CliArguments,
    ): CliResolvedRemoteTextInput {
        val slotArgs = arguments.toTextSlotArguments(spec)
        val selection = selectCliTextInputSlot(spec, slotArgs)
        if (selection is CliTextSlotSelection.Stdin) {
            if (arguments.stdinSlot == null) {
                throw CliStdinUsageException("Standard input is not enabled for '${spec.label}'.")
            }
            check(!stdinConsumed) { "Standard input has already been consumed by this command." }
            preflightCliRemoteStdinProtocol(
                config = config,
                workingDirectory = workingDirectory,
                contextHeaders = contextHeaders,
                allowInsecureLoopback = allowInsecureLoopback,
                preflightProtocol = preflightProtocolFn,
            )
            stdinConsumed = true
            val raw = readStdinFn(selection.limitBytes, selection.secret)
            return CliResolvedRemoteTextInput(
                spec = spec,
                slot = CliResolvedTextSlot.InlineText(normalizeCliTextSlotValue(spec, raw)),
                stdinConsumed = true,
            )
        }
        return resolveCliRemoteTextSelection(
            spec = spec,
            selection = selection,
            beforeStdinRead = {},
            readStdin = readStdinFn,
        )
    }

    suspend fun writeStdout(text: String): Boolean {
        if (text.isEmpty()) return true
        markWriteOrStreamStarted()
        return writeWithInterruptCheck(text, error = false)
    }

    suspend fun writeStderr(text: String): Boolean {
        if (text.isEmpty()) return true
        markWriteOrStreamStarted()
        return writeWithInterruptCheck(text, error = true)
    }

    private suspend fun writeWithInterruptCheck(text: String, error: Boolean): Boolean {
        val interruptActive = currentCoroutineContext()[CliInterruptActive]
        val written = withCliCredentialDiagnostics("Could not write CLI output.", config.token) {
            outputWriter(text, error)
        }
        if (!written && interruptActive?.interrupted == true) throw CliStartupInterrupted()
        return written
    }
}

internal fun CliArguments.toTextSlotArguments(spec: CliTextInputSlotSpec): CliTextSlotArguments {
    val optionNames = buildSet {
        when (val inline = spec.inlineSource) {
            CliTextInlineSource.None, is CliTextInlineSource.Positional -> Unit
            is CliTextInlineSource.Option -> add(inline.name)
        }
        add("--file")
        addAll(spec.mutuallyExclusiveOptions)
        addAll(spec.requiredPrereqOptionsWhenFileOrStdin)
    }
    val flagNames = buildSet {
        add("--stdin")
        addAll(spec.mutuallyExclusiveFlags)
        when (val req = spec.requirement) {
            is CliTextSlotRequirement.RequiredUnlessFlags -> addAll(req.flags)
            CliTextSlotRequirement.Required,
            CliTextSlotRequirement.Optional,
            is CliTextSlotRequirement.RequiredUnlessOptions,
            -> Unit
        }
    }
    return CliTextSlotArguments(
        positionals = positionals,
        options = buildMap {
            for (name in optionNames) {
                val vals = values(name)
                if (vals.isNotEmpty()) put(name, vals)
            }
        },
        flags = buildSet {
            for (name in flagNames) {
                if (flag(name)) add(name)
            }
        },
    )
}

internal fun List<McpManagedServerState>.toDynamicMcpCommands(): List<DynamicMcpCommand> =
    CliContract.projectDynamicCommands(
        asSequence()
            .filter { CliContract.isDynamicCandidate(it.serverName) }
            .map { DynamicMcpCommand(it.serverName, it.cliToolListSummary()) }
            .toList(),
    )

private fun McpManagedServerState.cliToolListSummary(): String {
    val cleaned = CliContract.singleLineSummary(description)
    if (cleaned.isNotBlank()) return cleaned
    val status = if (!enabled) {
        "disabled"
    } else {
        when (val state = connection) {
            null -> "not yet connected"
            McpClientState.Initializing -> "initializing"
            McpClientState.Connecting -> "connecting"
            McpClientState.AuthenticationBlocked -> "authentication required"
            McpClientState.Healthy -> "connected"
            McpClientState.Closed -> "closed"
            is McpClientState.Failed -> when (state.reason) {
                McpClientFailureReason.EnvironmentOffline -> "environment offline"
                else -> "connection failed: ${state.reason}"
            }
        }
    }
    val target = stdioEnvironmentId?.let { "; stdio environment '$it'" }.orEmpty()
    return CliContract.singleLineSummary("MCP server ($status$target).")
}

/**
 * Local-parse, shared-business-API CLI driver (R5).
 *
 * - Parses remote static and dynamic MCP commands locally once via [CliContract.parse] with
 *   `allowStdin = true`. Static help and pure syntax errors complete locally with zero network
 *   requests and zero fd 0 reads.
 * - Executes all 85 static leaves and dynamic MCP strictly over shared business HTTP APIs
 *   (`GlobalBusiness` / `AgentBusiness`); never falls back to legacy `POST /api/cli` and never
 *   replays unknown writes.
 * - Defaults to the complete registry built by [defaultCliBusinessLeafRegistry] (`buildComplete()`).
 */
internal class CliBusinessDriver(
    private val protocolVersion: String,
    private val env: (String) -> String?,
    private val registry: CliBusinessLeafRegistry = defaultCliBusinessLeafRegistry(),
    private val resolveBackend: suspend () -> CloudBackendConfig = { resolveCloudBackendConfig(env) },
    private val withInterrupt: suspend (suspend () -> Int) -> Int = { it() },
    private val currentWorkingDirectory: () -> String? = ::cliCurrentWorkingDirectory,
    private val readStdin: suspend (limit: Int, secret: Boolean) -> String = ::readCliStdinText,
    private val preflightProtocol: suspend (backendUrl: String, allowInsecureLoopback: Boolean) -> Unit =
        ::preflightCloudBackendProtocol,
    private val withBusinessClient: suspend (
        config: CloudBackendConfig,
        protocolVersion: String,
        allowInsecureLoopback: Boolean,
        block: suspend CoroutineScope.(BusinessHttpClient) -> CliBusinessOutput,
    ) -> CliBusinessOutput = { config, version, allowLoopback, block ->
        withCliBusinessHttpClient(config, version, allowLoopback, block)
    },
) {
    suspend fun execute(
        args: List<String>,
        output: (text: String, error: Boolean) -> Boolean,
    ): Int {
        val parseResult = CliContract.parse(
            args = args,
            dynamicCommands = null,
            options = CliParseOptions(allowStdin = true),
        )
        return when (parseResult) {
            is CliParseResult.Help -> handleParsedHelp(parseResult, output)
            is CliParseResult.UsageError -> emitRendered(
                CliRenderedOutput(
                    body = parseResult.text.withFinalNewline(),
                    exitCode = parseResult.exitCode,
                    resultKind = CliResultKind.Raw,
                ),
                output = output,
            )
            is CliParseResult.ParsedCommand -> handleParsedCommand(parseResult, output)
        }
    }

    /**
     * Renders root `--help` by reading the first frame of `G30` (`getMcpServersFlow`) without
     * refreshing or triggering OAuth, keeping initial 426 recovery strictly outside [readBudgetMillis].
     *
     * Returns `null` on missing config, timeout, or non-fatal failure so [dispatchCli] renders
     * offline root help with exit `0`. Propagates [CancellationException] and
     * [CliReentryVerificationException].
     */
    suspend fun executeRootHelp(
        readBudgetMillis: Long = DefaultRootHelpReadBudgetMillis,
        output: (text: String, error: Boolean) -> Boolean,
    ): Int? {
        val recovery = currentCoroutineContext()[CliLauncherRecovery]
        val config = try {
            resolveBackend()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            recovery?.ensureNotExpectingCredentialReentry()
            return null
        }
        val workingDirectory = currentWorkingDirectory()
        val contextHeaders = CliContextHeaders(env)
        val allowLoopback = allowCliLoopback(env)
        val dispatchCheck = CliReentryDispatchCheck(
            operationKind = CliReentryOperationKind.RootHelp,
            backendUrl = config.backendUrl,
            workingDirectory = workingDirectory,
            contextHeaders = contextHeaders,
            authCheck = config.toReentryAuthCheck(),
        )
        recovery?.verifyBeforeDispatch(dispatchCheck)

        var upgradeRequired: BusinessCallException? = null
        val renderedHelp = try {
            withTimeoutOrNull(readBudgetMillis) {
                var text: String? = null
                withInterrupt {
                    val result = withBusinessClient(config, protocolVersion, allowLoopback) { http ->
                        val servers = httpGlobalBusiness(http).getMcpServersFlow().first()
                        val helpText = CliContract.renderRootHelp(servers.toDynamicMcpCommands()).withFinalNewline()
                        CliBusinessOutput.Rendered(
                            CliRenderedOutput(body = helpText, exitCode = 0, resultKind = CliResultKind.Raw),
                        )
                    }
                    text = (result as? CliBusinessOutput.Rendered)?.output?.body
                    0
                }
                text
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BusinessCallException) {
            if (failure.isInitialUpgradeRequired()) {
                upgradeRequired = failure
                null
            } else {
                return null
            }
        } catch (_: Exception) {
            return null
        }

        if (upgradeRequired != null) {
            try {
                recovery?.recoverAndHandoff(dispatchCheck)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Pre-start handoff failure falls back cleanly to local offline root help (exit 0).
            }
            return null
        }

        val body = renderedHelp ?: return null
        return emitRendered(
            CliRenderedOutput(body = body, exitCode = 0, resultKind = CliResultKind.Raw),
            output = output,
        )
    }

    private suspend fun handleParsedHelp(
        help: CliParseResult.Help,
        output: (text: String, error: Boolean) -> Boolean,
    ): Int {
        val dynamicTarget = help.dynamicTarget
        if (dynamicTarget != null) {
            val dynamicHandler = checkNotNull(registry.dynamicMcp) {
                "Native CLI dynamic MCP handler is not registered."
            }
            return executeWithBusinessSession(
                outputMode = CliCommandOutputMode.Content,
                defaultPhase = "mcp_help",
                output = output,
            ) { ctx ->
                dynamicHandler.help(ctx, dynamicTarget)
            }
        }
        if (help.isRoot) {
            val status = executeRootHelp(DefaultRootHelpReadBudgetMillis, output)
            if (status != null) return status
            return emitRendered(
                CliRenderedOutput(
                    body = CliContract.renderRootHelp(dynamicCommands = null).withFinalNewline(),
                    exitCode = 0,
                    resultKind = CliResultKind.Raw,
                ),
                output = output,
            )
        }
        return emitRendered(
            CliRenderedOutput(
                body = help.text.withFinalNewline(),
                exitCode = 0,
                resultKind = CliResultKind.Raw,
            ),
            output = output,
        )
    }

    private suspend fun handleParsedCommand(
        parsed: CliParseResult.ParsedCommand,
        output: (text: String, error: Boolean) -> Boolean,
    ): Int = when (val command = parsed.command) {
        is CliCommand.Static -> {
            val outputMode = command.id.outputMode(
                wait = parsed.arguments.flag("--wait"),
                follow = parsed.arguments.flag("--follow"),
            )
            val defaultPhase = CliContract.defaultFailurePhase(command.id)
            val handler = checkNotNull(registry.handlerFor(command.id)) {
                "Native CLI business handler is not registered for ${command.id.name}."
            }
            executeWithBusinessSession(
                outputMode = outputMode,
                defaultPhase = defaultPhase,
                output = output,
            ) { ctx ->
                handler.execute(ctx, parsed.arguments)
            }
        }
        is CliCommand.DynamicMcp -> {
            val dynamicHandler = checkNotNull(registry.dynamicMcp) {
                "Native CLI dynamic MCP handler is not registered."
            }
            executeWithBusinessSession(
                outputMode = CliCommandOutputMode.Content,
                defaultPhase = "mcp_call",
                output = output,
            ) { ctx ->
                dynamicHandler.execute(ctx, command, parsed.arguments)
            }
        }
    }

    private suspend fun executeWithBusinessSession(
        outputMode: CliCommandOutputMode,
        defaultPhase: String,
        output: (text: String, error: Boolean) -> Boolean,
        executeLeaf: suspend (CliBusinessLeafContext) -> CliBusinessOutput,
    ): Int {
        val recovery = currentCoroutineContext()[CliLauncherRecovery]
        val config = try {
            resolveBackend()
        } catch (missing: MissingCloudBackendConfigurationException) {
            recovery?.ensureNotExpectingCredentialReentry()
            throw missing
        }
        val workingDirectory = currentWorkingDirectory()
        val contextHeaders = CliContextHeaders(env)
        val allowLoopback = allowCliLoopback(env)
        val dispatchCheck = CliReentryDispatchCheck(
            operationKind = CliReentryOperationKind.RemoteCommand,
            backendUrl = config.backendUrl,
            workingDirectory = workingDirectory,
            contextHeaders = contextHeaders,
            authCheck = config.toReentryAuthCheck(),
        )
        recovery?.verifyBeforeDispatch(dispatchCheck)

        return withInterrupt {
            var leafContext: CliBusinessLeafContext? = null
            val outcome = try {
                withBusinessClient(config, protocolVersion, allowLoopback) { http ->
                    val ctx = CliBusinessLeafContext(
                        config = config,
                        protocolVersion = protocolVersion,
                        allowInsecureLoopback = allowLoopback,
                        workingDirectory = workingDirectory,
                        contextHeaders = contextHeaders,
                        httpClient = http,
                        initialPhase = defaultPhase,
                        readStdinFn = readStdin,
                        preflightProtocolFn = preflightProtocol,
                        outputWriter = output,
                    ).also { leafContext = it }
                    executeLeaf(ctx)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (verificationFailure: CliReentryVerificationException) {
                throw verificationFailure
            } catch (stdinUsage: CliStdinUsageException) {
                throw stdinUsage
            } catch (preflightMismatch: BackendPreflightProtocolMismatch) {
                throw preflightMismatch
            } catch (usage: CliBusinessUsageException) {
                val safeMessage = (usage.message ?: "Invalid command input.")
                    .redactCliDiagnostic(listOf(config.token))
                CliBusinessOutput.Rendered(
                    CliRenderedOutput(
                        body = safeMessage.withFinalNewline(),
                        exitCode = 2,
                        resultKind = CliResultKind.Raw,
                    ),
                )
            } catch (rejected: CliOperationRejected) {
                val safeMessage = rejected.diagnostic.redactCliDiagnostic(listOf(config.token))
                val rendered = if (outputMode.toCliResultKind() == CliResultKind.Operation) {
                    cliOperationFailureOutput(
                        code = rejected.code,
                        message = safeMessage,
                        phase = leafContext?.operationPhase ?: defaultPhase,
                        outcome = CliOperationOutcome.Rejected,
                        agentId = leafContext?.activeAgentId,
                        rootAgentId = leafContext?.activeRootAgentId,
                        parentAgentId = leafContext?.activeParentAgentId,
                    )
                } else {
                    CliRenderedOutput(
                        body = safeMessage.withFinalNewline(),
                        exitCode = 1,
                        resultKind = CliResultKind.Raw,
                    )
                }
                CliBusinessOutput.Rendered(rendered)
            } catch (failure: BusinessCallException) {
                if (failure.isInitialUpgradeRequired() && leafContext?.canReenterOnUpgradeRequired != false) {
                    recovery?.recoverAndHandoff(dispatchCheck)
                }
                CliBusinessOutput.Rendered(
                    renderBusinessCallFailure(
                        failure = failure,
                        outputMode = outputMode,
                        context = leafContext,
                        defaultPhase = defaultPhase,
                        token = config.token,
                    ),
                )
            } catch (failure: Exception) {
                if (outputMode.toCliResultKind() == CliResultKind.Operation) {
                    val safeMessage = failure.cliDiagnostic(config.token)
                        .ifBlank { "Operation failed with an unconfirmed outcome." }
                    CliBusinessOutput.Rendered(
                        cliOperationFailureOutput(
                            code = "internal",
                            message = safeMessage,
                            phase = leafContext?.operationPhase ?: defaultPhase,
                            outcome = CliOperationOutcome.Unknown,
                            agentId = leafContext?.activeAgentId,
                            rootAgentId = leafContext?.activeRootAgentId,
                            parentAgentId = leafContext?.activeParentAgentId,
                            statusCode = 500,
                        ),
                    )
                } else {
                    throw CliCredentialFailure("Cloud backend command failed.", failure, config.token)
                }
            }

            when (outcome) {
                is CliBusinessOutput.Rendered -> emitRendered(outcome.output, output)
                is CliBusinessOutput.Streamed -> outcome.exitCode
            }
        }
    }

    private suspend fun emitRendered(
        rendered: CliRenderedOutput,
        output: (text: String, error: Boolean) -> Boolean,
    ): Int {
        if (rendered.body.isEmpty()) return rendered.exitCode
        val isErrorStream = rendered.resultKind != CliResultKind.Operation && rendered.exitCode != 0
        val interruptActive = currentCoroutineContext()[CliInterruptActive]
        val written = output(rendered.body, isErrorStream)
        if (!written && interruptActive?.interrupted == true) throw CliStartupInterrupted()
        return if (!written && rendered.exitCode == 0) 1 else rendered.exitCode
    }
}

private fun BusinessCallException.isInitialUpgradeRequired(): Boolean {
    val reported = (failure as? BusinessCallFailure.Reported)?.error ?: return false
    if (reported.code != BusinessErrorCode.UPGRADE_REQUIRED) return false
    return reported.effect == null || reported.effect == BusinessEffect.NotApplied
}

private fun renderBusinessCallFailure(
    failure: BusinessCallException,
    outputMode: CliCommandOutputMode,
    context: CliBusinessLeafContext?,
    defaultPhase: String,
    token: String,
): CliRenderedOutput {
    val fallbackPhase = context?.operationPhase ?: defaultPhase
    val isOperation = outputMode.toCliResultKind() == CliResultKind.Operation
    val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
    if (reported != null) {
        val structuredDetail = decodeBusinessRejectionDetail(reported)
        if (reported.code == BusinessErrorCode.INPUT_REJECTED && reported.effect == BusinessEffect.NotApplied) {
            val detail = formatInputRejectionMessage(structuredDetail as? BusinessRejectionDetail.Input, reported, token)
            return CliRenderedOutput(
                body = detail.withFinalNewline(),
                exitCode = 2,
                statusCode = reported.code.status,
                resultKind = CliResultKind.Raw,
            )
        }
        val phase = structuredDetail?.phase
            ?: reported.detailsStringField("phase")
            ?: fallbackPhase
        val code = when (structuredDetail) {
            is BusinessRejectionDetail.Target -> structuredDetail.reason.name.toSnakeCase()
            else -> reported.code.cliOperationErrorCode()
        }
        val message = formatReportedBusinessMessage(reported, structuredDetail, failure, token)
        val outcome = reported.effect.toCliOperationOutcome()
        return if (isOperation) {
            cliOperationFailureOutput(
                code = code,
                message = message,
                phase = phase,
                outcome = outcome,
                agentId = context?.activeAgentId ?: reported.detailsAgentIdField("agent_id"),
                rootAgentId = context?.activeRootAgentId ?: reported.detailsAgentIdField("root_agent_id"),
                parentAgentId = context?.activeParentAgentId ?: reported.detailsAgentIdField("parent_agent_id"),
                statusCode = reported.code.status,
            )
        } else {
            CliRenderedOutput(
                body = "${reported.code.name} (HTTP ${reported.code.status}): $message\n",
                exitCode = 1,
                statusCode = reported.code.status,
                resultKind = CliResultKind.Raw,
            )
        }
    }

    val (code, outcome, message, statusCode) = when (failure.failure) {
        BusinessCallFailure.NotSent -> Quad(
            "not_sent",
            CliOperationOutcome.Rejected,
            failure.cliDiagnostic(token).ifBlank { "Request could not be sent." },
            503,
        )
        BusinessCallFailure.Unconfirmed -> {
            val base = failure.cliDiagnostic(token).ifBlank { "Request outcome could not be confirmed." }
            Quad(
                failure.reportedError?.code?.cliOperationErrorCode() ?: "unconfirmed",
                CliOperationOutcome.Unknown,
                "$base The command outcome is unknown; the command was not replayed.",
                failure.reportedError?.code?.status ?: 503,
            )
        }
        BusinessCallFailure.Transient -> Quad(
            failure.reportedError?.code?.cliOperationErrorCode() ?: "unavailable",
            CliOperationOutcome.Unknown,
            failure.cliDiagnostic(token).ifBlank { "Cloud backend connection was interrupted." },
            failure.reportedError?.code?.status ?: 503,
        )
        is BusinessCallFailure.Reported -> error("Handled above.")
    }
    return if (isOperation) {
        cliOperationFailureOutput(
            code = code,
            message = message,
            phase = fallbackPhase,
            outcome = outcome,
            agentId = context?.activeAgentId,
            rootAgentId = context?.activeRootAgentId,
            parentAgentId = context?.activeParentAgentId,
            statusCode = statusCode,
        )
    } else {
        CliRenderedOutput(
            body = "$message\n",
            exitCode = 1,
            statusCode = statusCode,
            resultKind = CliResultKind.Raw,
        )
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

private fun decodeBusinessRejectionDetail(error: BusinessError): BusinessRejectionDetail? {
    if (error.code != BusinessErrorCode.INPUT_REJECTED && error.code != BusinessErrorCode.TARGET_REJECTED) {
        return null
    }
    val raw = error.details?.toString() ?: return null
    return try {
        BusinessJson.decode(BusinessRejectionDetail.serializer(), raw)
    } catch (_: Exception) {
        null
    }
}

private fun formatInputRejectionMessage(
    detail: BusinessRejectionDetail.Input?,
    error: BusinessError,
    token: String,
): String {
    if (detail != null) {
        val base = when (detail.reason) {
            BusinessInputRejectionReason.InvalidFileUtf8 -> "--file must contain valid UTF-8 text."
            BusinessInputRejectionReason.FileTooLarge -> "--file exceeds the maximum supported size."
            BusinessInputRejectionReason.DisallowedFileSource -> "--file must reference a regular file."
            BusinessInputRejectionReason.RelativePathRequiresEnvironment ->
                "Use an absolute path, ~/path or <env>:<path> for --file outside an Agent."
            BusinessInputRejectionReason.PathNotAbsoluteOnEnvironment ->
                "--file requires an absolute path or ~/path on the selected environment."
            BusinessInputRejectionReason.InvalidFilePath -> "Invalid --file path."
            BusinessInputRejectionReason.InvalidJsonPayload -> "Expected valid JSON input."
            BusinessInputRejectionReason.InvalidJsonObject -> "Expected a JSON object."
            BusinessInputRejectionReason.InvalidArguments -> "Invalid command arguments."
            BusinessInputRejectionReason.InvalidCwd -> "Invalid working directory."
            BusinessInputRejectionReason.InvalidModelConfiguration -> "Invalid model or runner configuration."
            BusinessInputRejectionReason.InvalidScheduleExpression -> "Invalid schedule trigger or expression."
            BusinessInputRejectionReason.InvalidImageFormat -> "Unsupported or invalid image input."
            BusinessInputRejectionReason.ImageTooLarge -> "Image input exceeds the maximum supported size."
            BusinessInputRejectionReason.EmptyInput -> "Input must not be empty."
            BusinessInputRejectionReason.InvalidAskPayload -> "Invalid ask payload."
            BusinessInputRejectionReason.DuplicateEventId -> "Duplicate --event ID."
            BusinessInputRejectionReason.TimeoutRequired -> "--timeout is required."
            BusinessInputRejectionReason.EventIdRequired -> "At least one --event ID is required."
            BusinessInputRejectionReason.MutuallyExclusiveOptions -> "Mutually exclusive options were supplied."
        }
        val fieldSuffix = detail.field?.let { " ($it)" }.orEmpty()
        return "$base$fieldSuffix".redactCliDiagnostic(listOf(token))
    }
    return (error.detailsStringField("message") ?: "Invalid command input (${error.code.name}).")
        .redactCliDiagnostic(listOf(token))
}

private fun formatReportedBusinessMessage(
    error: BusinessError,
    structured: BusinessRejectionDetail?,
    failure: BusinessCallException,
    token: String,
): String {
    val message = error.detailsStringField("message")
    val cause = error.detailsStringField("cause")
    val combined = when {
        message != null && cause != null && cause !in message -> "$message; $cause"
        message != null -> message
        structured is BusinessRejectionDetail.Target -> "Target rejected (${structured.reason.name.toSnakeCase()})."
        else -> failure.detail?.takeIf(String::isNotBlank) ?: "Operation rejected (${error.code.name})."
    }
    return combined.redactCliDiagnostic(listOf(token))
}

private fun BusinessError.detailsStringField(name: String): String? {
    val obj = details as? JsonObject ?: return null
    val primitive = obj[name] as? JsonPrimitive ?: return null
    return primitive.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
}

private fun BusinessError.detailsAgentIdField(name: String): AgentId? {
    val obj = details as? JsonObject ?: return null
    val primitive = obj[name] as? JsonPrimitive ?: return null
    return BusinessDecimal.intOrNull(primitive.content.trim())?.takeIf { it >= 0 }?.let(::AgentId)
}

private fun String.toSnakeCase(): String = buildString(length + 4) {
    for ((index, ch) in this@toSnakeCase.withIndex()) {
        if (ch.isUpperCase() && index > 0) append('_')
        append(ch.lowercaseChar())
    }
}
