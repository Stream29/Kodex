package io.github.stream29.kodex.cli.server.core

import com.github.ajalt.clikt.core.PrintHelpMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessReviewer
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.cli.server.contract.CliArguments as ContractArguments
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.originalAgentCallerElement
import io.github.stream29.kodex.cli.server.contract.CliCommand
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliNamespace
import io.github.stream29.kodex.cli.server.contract.CliParseResult
import io.github.stream29.kodex.cli.server.contract.DynamicMcpCommand
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.server.contract.cliTree
import io.github.stream29.kodex.cli.server.contract.dynamicMcpEpilog
import io.github.stream29.kodex.cli.server.contract.isDynamicCandidate
import io.github.stream29.kodex.cli.server.contract.mountDynamicCommands
import io.github.stream29.kodex.cli.server.contract.resolveCliParse
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private val cliEngineLogger = KotlinLogging.logger {}

public class CliContext(
    public val identity: CallerIdentity.Cli,
    public val request: CliInvocation,
    agentHeader: String? = null,
    invocationHeader: String? = null,
    internal val describe: (Throwable) -> String = { it.javaClass.simpleName },
    internal val forLog: (Throwable) -> Throwable = { IllegalStateException(describe(it)) },
    public val classifyFailure: ((Throwable) -> BusinessRejected?)? = null,
) {
    public val host: AgentCliHostKey? = when (identity) {
        is CallerIdentity.AgentCli -> identity.host
        is CallerIdentity.OperatorBearer -> null
    }
    public val agentId: Int? = host?.agentId?.value ?: agentHeader?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
    public val invocationId: String? = host?.invocationId ?: invocationHeader?.takeIf { it.isNotBlank() }
    public var requiresAgentDeliveryCheck: Boolean = false
        internal set

    // Called both for initial dispatch and when the HTTP writer collects a cold stream.
    public suspend fun <T> withVerifiedCaller(block: suspend () -> T): T =
        withContext(originalAgentCallerElement(identity.user)) {
            when (identity) {
                is CallerIdentity.OperatorBearer -> block()
                is CallerIdentity.AgentCli -> withAuthenticatedAgentCaller(identity.host.agentId, identity.host.invocationId, block)
            }
        }
}

/** An explicit target changes the resource, never the calling identity. */
internal fun CliContext.agentOrDefaultTarget(args: CliArguments): AgentId =
    optionalAgentTarget(args) ?: cliUsage("Specify --agent or use an Agent execution context.")

/** Optional target resolution for commands like `search` that do not require an Agent. */
internal fun CliContext.optionalAgentTarget(args: CliArguments): AgentId? = args.target

/** Target resolution for commands requiring an explicit `--agent` flag. */
internal fun CliArguments.requiredAgentId(): AgentId = checkNotNull(target) { "Missing validated Agent ID." }

public sealed interface CliResult {
    public val resultKind: CliResultKind

    public data class Text(
        public val body: String,
        public val exitCode: Int = 0,
        public val status: HttpStatusCode = HttpStatusCode.OK,
        override val resultKind: CliResultKind = CliResultKind.Raw,
    ) : CliResult

    public data class Stream(
        public val frames: Flow<CliStreamFrame>,
        public val onDisconnect: suspend () -> Unit = {},
        public val cancelOnDrain: Boolean = false,
        override val resultKind: CliResultKind = CliResultKind.Raw,
    ) : CliResult
}

internal val CliJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}

internal fun <T> cliJson(
    serializer: SerializationStrategy<T>,
    value: T,
    status: HttpStatusCode = HttpStatusCode.OK,
    exitCode: Int = 0,
): CliResult.Text = CliResult.Text(CliJson.encodeToString(serializer, value) + "\n", exitCode = exitCode, status = status)

internal fun cliJson(
    value: JsonElement,
    status: HttpStatusCode = HttpStatusCode.OK,
    exitCode: Int = 0,
): CliResult.Text = cliJson(JsonElement.serializer(), value, status = status, exitCode = exitCode)

internal class CliUsageException(message: String) : IllegalArgumentException(message)

internal fun cliUsage(message: String): Nothing = throw CliUsageException(message)

internal fun ResourceOwner?.cliOwner(): String = when (this) {
    is ResourceOwner.User -> "user"
    is ResourceOwner.Tenant -> "tenant"
    ResourceOwner.Platform -> "platform"
    null -> error("Missing resource owner.")
}

internal fun JsonElement.withOwner(owner: String): JsonObject = JsonObject(jsonObject + ("owner" to JsonPrimitive(owner)))

internal class CliArguments internal constructor(
    private val parsed: ContractArguments,
    val target: AgentId? = null,
    private val read: suspend (path: String, maxBytes: Int) -> String,
) {
    fun bind(target: AgentId?): CliArguments = if (target == null) this else CliArguments(parsed, target, read)

    val positionals: List<String> get() = parsed.positionals
    val explicitAgentId: Int? get() = parsed.explicitAgentId
    val validated: ParsedStaticArgs get() = parsed.parsed
    val writeScope: ResourceScope get() = checkNotNull(CliScope.parse(option("--scope"))?.owner)
    fun option(name: String): String? = parsed.option(name)
    fun flag(name: String): Boolean = parsed.flag(name)
    fun values(name: String): List<String> = parsed.values(name)

    val hasFile: Boolean get() = option("--file") != null

    suspend fun readFile(maxBytes: Int = 1024 * 1024): String? = option("--file")?.let { read(it, maxBytes) }

    suspend fun textInput(option: String = "--message"): String? = option(option) ?: readFile()

    suspend fun jsonInput(): JsonElement? = textInput("--json")?.let {
        try {
            Json.parseToJsonElement(it)
        } catch (_: IllegalArgumentException) {
            cliUsage("Expected valid JSON input.")
        }
    }
}

internal inline fun <reified T : ParsedStaticArgs> CliArguments.requireParsed(): T =
    validated as? T ?: error("Unexpected parsed arguments ${validated::class.simpleName} for ${T::class.simpleName}.")

internal fun CliArguments.mcpServerNameOperand(): String =
    positionals.single().also { if (it.isBlank()) cliUsage("An MCP server name must not be blank.") }

internal typealias CliHandler = suspend CliContext.(CliArguments) -> CliResult

internal class CliSlot<T>(val name: String, val access: CliAccess) {
    private var handler: (suspend CliContext.(T) -> CliResult)? = null

    fun register(block: suspend CliContext.(T) -> CliResult) {
        check(handler == null) { "Duplicate remote CLI handler: $name" }
        handler = block
    }

    fun requireRegistered(): Unit = check(handler != null) { "Missing remote CLI handler: $name" }

    suspend fun dispatch(
        context: CliContext, input: T, reviewer: AgentAccessReviewer,
        agent: AgentId? = null, denied: suspend () -> CliResult = { throw AgentNotFound() },
    ): CliResult {
        if (!access.review(context, reviewer, agent)) return denied()
        return checkNotNull(handler).invoke(context, input)
    }
}

/** Execution bindings only. Command paths, options, and help belong to CliContract. */
public class CliHandlers(private val reviewer: AgentAccessReviewer) {
    private val slots = mutableListOf<CliSlot<*>>()
    private fun <T> slot(name: String, access: CliAccess): CliSlot<T> =
        CliSlot<T>(name, access).also { slots.add(it) }

    private val commands = CliCommandId.entries.associateWith { slot<CliArguments>(it.name, it.access()) }
    private val alternatives = mutableMapOf<CliCommandId, Pair<String, CliSlot<CliArguments>>>()

    private fun variant(id: CliCommandId, flag: String, access: CliAccess): CliSlot<CliArguments> {
        val slot = slot<CliArguments>("${id.name} $flag", access)
        check(alternatives.putIfAbsent(id, flag to slot) == null)
        return slot
    }

    internal val followTerminal = variant(CliCommandId.ScriptRead, "--follow", CliCommandId.ScriptRead.access())
    internal val createAskAndWait = variant(CliCommandId.AskCreate, "--wait", CliCommandId.AskCreate.access())
    internal val addMcpWithOAuth = variant(CliCommandId.McpAdd, "--oauth", nonAgentAccess)
    internal val allSchedules = variant(CliCommandId.ScheduleList, "--all", CliAccess(AgentAction.Personal, CliTarget.Collection))
    internal val resumeTerminal = slot<CliResumeCursor.TerminalFollow>("resume TerminalFollow", followTerminal.access)
    internal val resumeOAuth = slot<CliResumeCursor.OAuthAttempt>("resume OAuthAttempt", nonAgentAccess)

    internal fun command(id: CliCommandId, handler: CliHandler) {
        commands.getValue(id).register(handler)
    }

    internal fun bindings(): Map<String, CliAccess> {
        return slots.associate {
            it.requireRegistered()
            it.name to it.access
        }.also { check(it.size == slots.size) }
    }

    internal suspend fun execute(context: CliContext, id: CliCommandId, args: CliArguments): CliResult {
        val slot = alternatives[id]?.takeIf { args.flag(it.first) }?.second ?: commands.getValue(id)
        val target = slot.access.target.resolve(context, args)
        // Host restrictions must not depend on whether the requested address exists.
        if (id == CliCommandId.AskCreate && context.host != null && target != context.host.agentId) {
            if (args.flag("--wait")) rejectBusiness(BusinessErrorCode.FORBIDDEN)
            rejectBusiness(
                BusinessErrorCode.FORBIDDEN,
                "An Agent may only create questions for itself; users may only target a root Agent.",
            )
        }
        if (id == CliCommandId.AgentCommit && context.agentId != null && target?.value != context.agentId) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN, "An Agent can record progress only for itself.")
        }
        // An omitted --agent requests pending child asks of the verified host. Keep the
        // handler input null: passing the host instead would request its own history.
        val reviewed = target ?: context.host?.agentId?.takeIf { slot.access.target == CliTarget.ExplicitOrChildAsks }
        return slot.dispatch(context, args.bind(target), reviewer, reviewed) {
            context.deniedAgentTarget(id, checkNotNull(reviewed), args)
        }
    }

    internal suspend fun resume(context: CliContext, cursor: CliResumeCursor): CliResult =
        when (cursor) {
            is CliResumeCursor.TerminalFollow -> resumeTerminal.dispatch(context, cursor, reviewer)
            is CliResumeCursor.OAuthAttempt -> resumeOAuth.dispatch(context, cursor, reviewer)
        }
}

internal inline fun <T> withCliRejections(block: () -> T): T = try {
    block()
} catch (failure: Exception) {
    throw failure.normalizeRejection()
}

internal fun Exception.cliDomainBusinessErrorCodeOrNull(): BusinessErrorCode? = when (this) {
    is AskUserUnavailable -> BusinessErrorCode.ASK_UNAVAILABLE
    is AgentNotFound -> BusinessErrorCode.AGENT_NOT_FOUND
    is RevertClockMismatchException -> BusinessErrorCode.REVERT_CLOCK_MISMATCH
    is DynamicEventException -> toBusinessRejected().code
    else -> null
}

public class CliEngine internal constructor(
    private val handlers: CliHandlers,
    private val dynamic: CliDynamicMcpCommands?,
    private val media: CliMediaGateway?,
) {
    public constructor(handlers: CliHandlers, media: CliMediaGateway? = null) : this(handlers, null, media)

    public val accessBindings: Map<String, String> = buildMap {
        putAll(handlers.bindings())
        if (dynamic != null) {
            put("DynamicMcp", nonAgentAccess)
            put("DynamicMcp image", dynamic.imageAccess)
        }
    }.mapValues { (_, binding) -> "${binding.action ?: "NonAgent"}:${binding.target}" }

    public suspend fun execute(context: CliContext): CliResult {
        var operationPhase: String? = null
        return try {
            context.withVerifiedCaller {
                when (val invocation = context.request) {
                    is CliInvocation.Command -> executeCommand(context, invocation) { phase ->
                        operationPhase = phase
                    }
                    is CliInvocation.Resume -> {
                        if (invocation.cursor is CliResumeCursor.OAuthAttempt) {
                            operationPhase = "oauth_resume"
                        }
                        handlers.resume(context, invocation.cursor)
                    }
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: CliUsageException) {
            CliResult.Text("${failure.message}\n", exitCode = 2, resultKind = CliResultKind.Raw)
        } catch (failure: CliMediaFailure) {
            val phase = operationPhase
            if (phase == null || failure.exitCode == 2) {
                failure.toResult()
            } else {
                cliOperationFailure(
                    code = failure.errorCode(),
                    message = failure.message ?: failure.errorCode(),
                    phase = phase,
                    outcome = CliOperationOutcome.Rejected,
                    status = failure.status,
                )
            }
        } catch (failure: CliOperationRejected) {
            val phase = operationPhase
            if (phase != null) {
                cliOperationFailure(failure.code, failure.diagnostic, phase, CliOperationOutcome.Rejected)
            } else {
                CliResult.Text("${failure.diagnostic}\n", exitCode = 1, resultKind = CliResultKind.Raw)
            }
        } catch (failure: BusinessRejected) {
            val phase = operationPhase
            if (phase != null) {
                cliOperationBusinessFailure(failure, phase = phase, describe = context.describe)
            } else {
                cliBusinessFailure(failure, describe = context.describe)
            }
        } catch (failure: Exception) {
            val phase = operationPhase
            val rejection = failure.normalizeRejection() as? BusinessRejected
                ?: failure.cliDomainBusinessErrorCodeOrNull()?.let {
                    BusinessRejected(it, BusinessEffect.NotApplied, message = failure.message, cause = failure)
                }
            if (rejection != null) {
                if (phase != null) {
                    cliOperationBusinessFailure(rejection, phase = phase, describe = context.describe)
                } else {
                    cliBusinessFailure(rejection, describe = context.describe)
                }
            } else if (phase != null) {
                val classified = context.classifyFailure?.invoke(failure)
                if (classified != null) {
                    cliOperationBusinessFailure(
                        classified,
                        phase = phase,
                        describe = context.describe,
                        outcome = classified.effect?.toCliOperationOutcome() ?: CliOperationOutcome.Unknown,
                    )
                } else {
                    cliEngineLogger.error(context.forLog(failure)) {
                        "Unhandled CLI operation failure (phase=$phase)."
                    }
                    cliOperationBusinessFailure(
                        code = BusinessErrorCode.INTERNAL,
                        phase = phase,
                        message = "Operation failed with an unconfirmed outcome.",
                        outcome = CliOperationOutcome.Unknown,
                    )
                }
            } else {
                throw failure
            }
        }
    }

    private suspend fun executeCommand(
        context: CliContext,
        invocation: CliInvocation.Command,
        onOperationPhase: (String) -> Unit,
    ): CliResult {
        val args = invocation.args
        val top = args.firstOrNull()
        val candidate = top?.takeIf { dynamic != null && isDynamicCandidate(it) }
        val deferDiscovery = candidate != null && args.size > 1 && candidate[0] in "@+/" && '=' in candidate
        var discoveredCommands: List<DynamicMcpCommand>? = when {
            dynamic == null -> emptyList()
            candidate != null && !deferDiscovery -> dynamic.discover()
            else -> null
        }
        val root = cliTree(discoveredCommands.orEmpty())

        suspend fun handleHelp(error: PrintHelpMessage, dynamicTarget: CliCommand.DynamicMcp?): CliResult {
            if (dynamicTarget != null) return checkNotNull(dynamic).help(dynamicTarget)
            if (error.context?.command == root) {
                val commands = discoveredCommands
                    ?: checkNotNull(dynamic).discover().also { discoveredCommands = it }
                root.epilog = dynamicMcpEpilog(commands)
            }
            return CliResult.Text(root.getFormattedHelp(error).orEmpty().withFinalNewline())
        }

        suspend fun handleParsed(parsed: CliParseResult.ParsedCommand): CliResult {
            val arguments = CliArguments(parsed.arguments) { path, maxBytes ->
                val gateway = media ?: throw CliMediaFailure("Daemon file access is unavailable.", HttpStatusCode.ServiceUnavailable)
                gateway.readText(context.host?.environmentId, invocation.cwd, path, maxBytes)
            }
            return when (val command = parsed.command) {
                is CliCommand.Static -> {
                    val mode = command.id.outputMode(
                        wait = parsed.arguments.flag("--wait"),
                        follow = parsed.arguments.flag("--follow"),
                    )
                    if (mode.toCliResultKind() == CliResultKind.Operation) {
                        onOperationPhase(command.id.defaultFailurePhase())
                    }
                    handlers.execute(context, command.id, arguments)
                }
                is CliCommand.DynamicMcp -> checkNotNull(dynamic).execute(context, command, arguments)
            }
        }

        val usageResult = resolveCliParse(
            root = root,
            args = args,
            onHelp = { help, dynamicTarget -> return handleHelp(help, dynamicTarget) },
            onUsageError = { error -> error },
            onParsed = { parsed -> return handleParsed(parsed) },
        )
        if (deferDiscovery && usageResult.namespace == CliNamespace.DynamicMcp) {
            val discovered = checkNotNull(dynamic).discover().also { discoveredCommands = it }
            if (root.mountDynamicCommands(discovered)) {
                return resolveCliParse(
                    root = root,
                    args = args,
                    onHelp = { help, dynamicTarget -> handleHelp(help, dynamicTarget) },
                    onUsageError = { retried ->
                        CliResult.Text(retried.text.withFinalNewline(), exitCode = retried.exitCode)
                    },
                    onParsed = { parsed -> handleParsed(parsed) },
                )
            }
        }
        return CliResult.Text(usageResult.text.withFinalNewline(), exitCode = usageResult.exitCode)
    }
}

internal fun String.withFinalNewline(): String = if (endsWith('\n')) this else "$this\n"

private fun CliCommandId.defaultFailurePhase(): String = when (this) {
    CliCommandId.ProviderList,
    CliCommandId.ProviderAddCodexApi,
    CliCommandId.ProviderAddDeepSeekResponses,
    CliCommandId.ProviderAddGeminiInteractions,
    CliCommandId.ProviderUpdate,
    CliCommandId.ProviderDelete,
    CliCommandId.ProviderTest,
    CliCommandId.ProviderRouting,
    CliCommandId.ProviderModelsList,
    CliCommandId.ProviderModelsRefresh,
    CliCommandId.ProviderLogin,
    CliCommandId.ProviderTransferScope,
    -> "provider_${path.drop(1).joinToString("_")}"
    else -> path.joinToString("_")
}

public fun cliBusinessFailure(code: BusinessErrorCode): CliResult.Text = CliResult.Text(
    body = "${code.name}\n",
    exitCode = 1,
    status = HttpStatusCode.fromValue(code.status),
)

public fun cliBusinessFailure(
    failure: BusinessRejected,
    fallbackDiagnostic: String? = null,
    describe: (Throwable) -> String,
): CliResult.Text {
    val diagnostic = formatCliBusinessDiagnostic(failure, fallbackDiagnostic, describe)
        ?: return cliBusinessFailure(failure.code)
    return CliResult.Text(
        body = "${failure.code.name} (HTTP ${failure.code.status}): $diagnostic\n",
        exitCode = 1,
        status = HttpStatusCode.fromValue(failure.code.status),
    )
}

internal fun formatCliBusinessDiagnostic(
    failure: BusinessRejected,
    fallbackDiagnostic: String? = null,
    describe: (Throwable) -> String,
): String? {
    val parts = mutableListOf<String>()
    fun addPart(raw: String?) {
        val clean = raw?.trim()?.takeIf(String::isNotEmpty)
            ?.protectDiagnosticCredentials()
            ?.singleLineDiagnostic()
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return
        if (parts.any { existing -> existing == clean || clean in existing }) return
        parts.removeAll { existing -> existing in clean }
        parts += clean
    }

    val wireFailure = failure.cause as? BusinessWireException
    if (wireFailure != null) {
        addPart(failure.details)
        addPart(failure.message)
        addPart(wireFailure.message)
    } else {
        addPart(failure.details)
        addPart(failure.message)
        failure.cause?.let { cause ->
            val unwrapped = unwrapGlobalRejectionCause(cause)
            if (unwrapped != null) {
                val sameMessageOnly = unwrapped.cause == null &&
                    unwrapped.suppressed.isEmpty() &&
                    unwrapped.message?.trim()?.protectDiagnosticCredentials()?.singleLineDiagnostic() in parts
                if (!sameMessageOnly) {
                    addPart(describe(unwrapped))
                }
            }
        }
    }
    if (parts.isEmpty()) addPart(fallbackDiagnostic)
    return parts.takeIf { it.isNotEmpty() }?.joinToString("; ")?.boundDiagnostic(2048)
}

private fun unwrapGlobalRejectionCause(cause: Throwable): Throwable? {
    if (cause is IllegalArgumentException) {
        val original = generateSequence(cause) { it.cause as? IllegalArgumentException }.last()
        val marker = original.cause
        if (marker is GlobalOperationRejected || marker is io.github.stream29.kodex.agentschedule.contract.ScheduleRejection ||
            (marker is io.github.stream29.kodex.provider.catalog.ProviderRejection && marker.globalMarker)
        ) {
            return marker.cause ?: original.suppressed.firstOrNull()
        }
    }
    return cause
}
