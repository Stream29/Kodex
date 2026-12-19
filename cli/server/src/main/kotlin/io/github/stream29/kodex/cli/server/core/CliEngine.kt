package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.cli.contract.CliArguments as ContractArguments
import io.github.stream29.kodex.cli.contract.CliCommand
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.CliNamespace
import io.github.stream29.kodex.cli.contract.CliParseResult
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

public class CliContext(
    public val identity: CallerIdentity.Cli,
    public val request: CliInvocation,
    agentHeader: String? = null,
    invocationHeader: String? = null,
    internal val describe: (Throwable) -> String = { it.javaClass.simpleName },
    internal val forLog: (Throwable) -> Throwable = { IllegalStateException(describe(it)) },
) {
    public val host: AgentCliHostKey? = when (identity) {
        is CallerIdentity.AgentCli -> identity.host
        is CallerIdentity.OperatorBearer -> null
    }
    public val agentId: Int? = host?.agentId?.value ?: agentHeader?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
    public val invocationId: String? = host?.invocationId ?: invocationHeader?.takeIf { it.isNotBlank() }

    public suspend fun <T> withVerifiedCaller(block: suspend () -> T): T = when (identity) {
        is CallerIdentity.OperatorBearer -> block()
        is CallerIdentity.AgentCli -> withAuthenticatedAgentCaller(identity.host.agentId, identity.host.invocationId, block)
    }
}

/** An explicit target changes the resource, never the calling identity. */
internal fun CliContext.agentOrDefaultTarget(args: CliArguments): AgentId =
    optionalAgentTarget(args) ?: cliUsage("Specify --agent or use an Agent execution context.")

/** Optional target resolution for commands like `search` that do not require an Agent. */
internal fun CliContext.optionalAgentTarget(args: CliArguments): AgentId? =
    args.explicitAgentId() ?: agentId?.let(::AgentId)

/** Target resolution for commands requiring an explicit `--agent` flag. */
internal fun CliArguments.requiredAgentId(): AgentId =
    explicitAgentId() ?: cliUsage("Missing required --agent ID.")

private fun CliArguments.explicitAgentId(): AgentId? = option("--agent")?.let { raw ->
    AgentId(raw.toIntOrNull()?.takeIf { it >= 0 } ?: cliUsage("Invalid --agent ID."))
}

public sealed interface CliResult {
    public data class Text(public val body: String, public val exitCode: Int = 0, public val status: HttpStatusCode = HttpStatusCode.OK) : CliResult
    public data class Stream(
        public val frames: Flow<CliStreamFrame>,
        public val onDisconnect: suspend () -> Unit = {},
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

internal class CliArguments internal constructor(
    private val parsed: ContractArguments,
    val stdin: String?,
) {
    val positionals: List<String> get() = parsed.positionals
    fun option(name: String): String? = parsed.option(name)
    fun flag(name: String): Boolean = parsed.flag(name)
    fun values(name: String): List<String> = parsed.values(name)
    fun typeFilter(): Set<String>? = parsed.typeFilter()
    fun operand(index: Int, name: String): String = positionals.getOrNull(index) ?: cliUsage("Missing $name.")

    fun operands(min: Int, max: Int = min) {
        if (positionals.size !in min..max) {
            cliUsage("Expected ${if (min == max) "$min" else "$min–$max"} positional argument(s).")
        }
    }

    fun textInput(option: String = "--message", required: Boolean = true): String? {
        val inline = option(option)
        val useStdin = flag("--stdin")
        if (inline != null && useStdin) cliUsage("$option and --stdin are mutually exclusive.")
        val value = if (useStdin) stdin ?: cliUsage("--stdin requires standard input.") else inline
        if (value == null && required) cliUsage("Specify $option or --stdin.")
        return value
    }

    fun jsonInput(required: Boolean = true): JsonElement? = textInput("--json", required)?.let {
        try {
            Json.parseToJsonElement(it)
        } catch (_: IllegalArgumentException) {
            cliUsage("Expected valid JSON input.")
        }
    }
}

internal typealias CliHandler = suspend CliContext.(CliArguments) -> CliResult

/** Execution bindings only. Command paths, options, help and stdin policy belong to CliContract. */
public class CliHandlers {
    private val commands = mutableMapOf<CliCommandId, CliHandler>()
    internal var followTerminal: CliHandler? = null
    internal var createAskAndWait: CliHandler? = null
    internal var addMcpWithOAuth: CliHandler? = null
    internal var resumeTerminal: (suspend CliContext.(CliResumeCursor.TerminalFollow) -> CliResult)? = null
    internal var resumeEvent: (suspend CliContext.(CliResumeCursor.EventAwait) -> CliResult)? = null
    internal var resumeOAuth: (suspend CliContext.(CliResumeCursor.OAuthAttempt) -> CliResult)? = null

    internal fun command(id: CliCommandId, handler: CliHandler) {
        check(id.namespace == CliNamespace.RemoteStatic && commands.putIfAbsent(id, handler) == null) {
            "Invalid or duplicate remote CLI handler: $id"
        }
    }

    internal suspend fun execute(context: CliContext, id: CliCommandId, args: CliArguments): CliResult {
        val handler = when {
            id == CliCommandId.TerminalRead && args.flag("--follow") -> followTerminal
            id == CliCommandId.AskCreate && args.flag("--wait") -> createAskAndWait
            id == CliCommandId.McpAdd && args.flag("--oauth") -> addMcpWithOAuth
            else -> commands[id]
        } ?: return cliBusinessFailure(BusinessErrorCode.UNAVAILABLE)
        return handler(context, args)
    }

    internal suspend fun resume(context: CliContext, cursor: CliResumeCursor): CliResult =
        when (cursor) {
            is CliResumeCursor.TerminalFollow -> resumeTerminal?.invoke(context, cursor)
            is CliResumeCursor.EventAwait -> resumeEvent?.invoke(context, cursor)
            is CliResumeCursor.OAuthAttempt -> resumeOAuth?.invoke(context, cursor)
        } ?: cliBusinessFailure(BusinessErrorCode.UNAVAILABLE)
}

public class CliEngine internal constructor(
    private val handlers: CliHandlers,
    private val dynamic: CliDynamicMcpCommands?,
) {
    public constructor(handlers: CliHandlers) : this(handlers, null)

    public suspend fun execute(context: CliContext): CliResult = try {
        context.withVerifiedCaller {
            when (val invocation = context.request) {
                is CliInvocation.Command -> executeCommand(context, invocation)
                is CliInvocation.Resume -> handlers.resume(context, invocation.cursor)
                CliInvocation.DiscoverDynamicCommands -> {
                    val commands = dynamic?.discover().orEmpty().map { CliDynamicCommand(it.name, it.summary) }
                    CliResult.Text(CliWireProtocol.encodeDynamicCommands(commands) + "\n")
                }
            }
        }
    } catch (failure: CliUsageException) {
        CliResult.Text("${failure.message}\n", exitCode = 2)
    } catch (failure: CliMediaFailure) {
        failure.toResult()
    } catch (failure: BusinessRejected) {
        cliBusinessFailure(failure, describe = context.describe)
    }

    private suspend fun executeCommand(context: CliContext, invocation: CliInvocation.Command): CliResult {
        val static = CliContract.parse(invocation.args, dynamicCommands = emptyList())
        val parsed = when {
            dynamic != null && (static is CliParseResult.Help && static.isRoot ||
                static is CliParseResult.UsageError && static.namespace == CliNamespace.DynamicMcp) ->
                CliContract.parse(invocation.args, dynamicCommands = dynamic.discover())
            else -> static
        }
        return when (parsed) {
            is CliParseResult.Help -> parsed.dynamicTarget?.let { checkNotNull(dynamic).help(it) }
                ?: CliResult.Text(parsed.text.withFinalNewline())
            is CliParseResult.UsageError -> CliResult.Text(parsed.text.withFinalNewline(), exitCode = parsed.exitCode)
            is CliParseResult.ParsedCommand -> {
                if (parsed.backend != null) cliUsage("Connection options are not accepted in /cli argv.")
                val stdin = parsed.stdinSpec?.let { spec ->
                    val value = invocation.stdin ?: cliUsage("--stdin requires standard input.")
                    val isStructuredSql = (parsed.command as? CliCommand.Static)?.id == CliCommandId.AgentSql
                    val limit = if (isStructuredSql) CliWireProtocol.MaxStdinBytes else spec.maxBytes
                    if (value.encodeToByteArray().size > limit) {
                        cliUsage("--stdin exceeds $limit UTF-8 bytes.")
                    }
                    value
                }
                val args = CliArguments(parsed.arguments, stdin)
                when (val command = parsed.command) {
                    is CliCommand.Static -> {
                        if (command.namespace != CliNamespace.RemoteStatic) cliUsage("This command runs locally.")
                        handlers.execute(context, command.id, args)
                    }
                    is CliCommand.DynamicMcp -> checkNotNull(dynamic).execute(context, command, args)
                }
            }
        }
    }
}

internal fun String.withFinalNewline(): String = if (endsWith('\n')) this else "$this\n"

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
        val marker = original.cause as? GlobalOperationRejected
        if (marker != null) {
            return marker.cause ?: original.suppressed.firstOrNull()
        }
    }
    return cause
}
