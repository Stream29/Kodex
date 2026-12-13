package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.boundDiagnostic
import io.github.stream29.kodex.app.cloudbackend.businessDiagnostic
import io.github.stream29.kodex.app.cloudbackend.protectDiagnosticCredentials
import io.github.stream29.kodex.app.cloudbackend.singleLineDiagnostic
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessWireException
import io.github.stream29.kodex.backend.http.CliDynamicCommand
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.cli.contract.CliArguments as ContractArguments
import io.github.stream29.kodex.cli.contract.CliCommand
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.CliNamespace
import io.github.stream29.kodex.cli.contract.CliParseResult
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

internal sealed interface CliResult {
    data class Text(val body: String, val exitCode: Int = 0, val status: HttpStatusCode = HttpStatusCode.OK) : CliResult
    /** A null frame is an SSE keepalive comment, not a CLI protocol event. */
    data class Stream(
        val frames: Flow<CliStreamFrame?>,
        val onDisconnect: (suspend (reconnectFlushed: Boolean) -> Unit)? = null,
        val onSettled: (suspend () -> Unit)? = null,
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
internal class CliHandlers {
    private val commands = mutableMapOf<CliCommandId, CliHandler>()
    var followTerminal: CliHandler? = null
    var createAskAndWait: CliHandler? = null
    var addMcpWithOAuth: CliHandler? = null
    var resumeTerminal: (suspend CliContext.(CliResumeCursor.TerminalFollow) -> CliResult)? = null
    var resumeEvent: (suspend CliContext.(CliResumeCursor.EventAwait) -> CliResult)? = null
    var resumeAsk: (suspend CliContext.(CliResumeCursor.AskWait) -> CliResult)? = null
    var resumeOAuth: (suspend CliContext.(CliResumeCursor.OAuthAttempt) -> CliResult)? = null

    fun command(id: CliCommandId, handler: CliHandler) {
        check(id.namespace == CliNamespace.RemoteStatic && commands.putIfAbsent(id, handler) == null) {
            "Invalid or duplicate remote CLI handler: $id"
        }
    }

    suspend fun execute(context: CliContext, id: CliCommandId, args: CliArguments): CliResult {
        val handler = when {
            id == CliCommandId.TerminalRead && args.flag("--follow") -> followTerminal
            id == CliCommandId.AskCreate && args.flag("--wait") -> createAskAndWait
            id == CliCommandId.McpAdd && args.flag("--oauth") -> addMcpWithOAuth
            else -> commands[id]
        } ?: return cliBusinessFailure(BusinessErrorCode.UNAVAILABLE)
        return handler(context, args)
    }

    suspend fun resume(context: CliContext, cursor: CliResumeCursor): CliResult =
        when (cursor) {
            is CliResumeCursor.TerminalFollow -> resumeTerminal?.invoke(context, cursor)
            is CliResumeCursor.EventAwait -> resumeEvent?.invoke(context, cursor)
            is CliResumeCursor.AskWait -> resumeAsk?.invoke(context, cursor)
            is CliResumeCursor.OAuthAttempt -> resumeOAuth?.invoke(context, cursor)
        } ?: cliBusinessFailure(BusinessErrorCode.UNAVAILABLE)
}

internal class CliEngine(
    private val handlers: CliHandlers,
    private val dynamic: CliDynamicMcpCommands? = null,
) {
    suspend fun execute(context: CliContext): CliResult = try {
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
        cliBusinessFailure(failure)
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

internal fun cliBusinessFailure(code: BusinessErrorCode): CliResult.Text = CliResult.Text(
    body = "${code.name}\n",
    exitCode = 1,
    status = HttpStatusCode.fromValue(code.status),
)

internal fun cliBusinessFailure(
    failure: BusinessRejected,
    fallbackDiagnostic: String? = null,
): CliResult.Text {
    val diagnostic = formatCliBusinessDiagnostic(failure, fallbackDiagnostic)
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
                    addPart(unwrapped.businessDiagnostic())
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
