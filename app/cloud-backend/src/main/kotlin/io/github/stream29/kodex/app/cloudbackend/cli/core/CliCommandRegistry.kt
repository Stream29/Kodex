package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliStreamFrame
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

internal data class CliOption(
    val name: String,
    val value: String? = null,
    val description: String = "",
    val aliases: List<String> = emptyList(),
    val repeatable: Boolean = false,
)

internal class CliUsageException(message: String) : IllegalArgumentException(message)

internal fun cliUsage(message: String): Nothing = throw CliUsageException(message)

internal class CliArguments internal constructor(
    val positionals: List<String>,
    private val options: Map<String, List<String>>,
    val stdin: String?,
) {
    fun option(name: String): String? = values(name).singleOrNull()
    fun flag(name: String): Boolean = name in options
    fun values(name: String): List<String> = options[name].orEmpty()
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

internal class CliCommandRegistry {
    internal val root = CliCommandNode()

    fun group(
        vararg path: String,
        summary: String,
    ) {
        val node = register(path, summary, emptyList(), "", "")
        if (summary.isNotEmpty()) node.summary = summary
    }

    fun command(
        vararg path: String,
        summary: String,
        options: List<CliOption> = emptyList(),
        usage: String = "",
        epilog: String = "",
        handler: CliHandler,
    ) {
        val node = register(path, summary, options, usage, epilog)
        check(node.handler == null) { "Duplicate CLI command: ${path.joinToString(" ")}" }
        node.handler = handler
    }

    /** A stream can be a whole command, or a flag-selected variant of the existing short command. */
    fun streaming(
        vararg path: String,
        summary: String,
        options: List<CliOption> = emptyList(),
        usage: String = "",
        epilog: String = "",
        whenFlag: String? = null,
        acceptsInputFiles: Boolean = false,
        handler: CliHandler,
    ) {
        val node = register(path, summary, options, usage, epilog)
        if (whenFlag == null) {
            check(node.handler == null) { "Duplicate CLI command: ${path.joinToString(" ")}" }
            node.handler = handler
            node.acceptsInputFiles = acceptsInputFiles
        } else {
            require(node.options[whenFlag]?.value == null && whenFlag in node.options)
            check(node.variants.putIfAbsent(whenFlag, CliVariant(handler, acceptsInputFiles)) == null)
        }
    }

    private fun register(
        path: Array<out String>,
        summary: String,
        options: List<CliOption>,
        usage: String,
        epilog: String,
    ): CliCommandNode {
        require(path.isNotEmpty() && path.all { it.isNotBlank() && !it.startsWith('-') && it.none(Char::isWhitespace) })
        val node = path.fold(root) { parent, word -> parent.children.getOrPut(word, ::CliCommandNode) }
        if (node.summary.isEmpty()) node.summary = summary
        if (node.usage.isEmpty()) node.usage = usage
        if (node.epilog.isEmpty()) node.epilog = epilog
        for (option in options) {
            require(option.name.startsWith("--") && option.name != "--help" && "-h" !in option.aliases &&
                "--help" !in option.aliases)
            for (name in listOf(option.name) + option.aliases) {
                val previous = node.options.putIfAbsent(name, option)
                check(previous == null || previous == option) { "Conflicting CLI option: $name" }
            }
        }
        return node
    }
}

internal data class CliVariant(val handler: CliHandler, val acceptsInputFiles: Boolean)

internal class CliCommandNode {
    val children = linkedMapOf<String, CliCommandNode>()
    val options = linkedMapOf<String, CliOption>()
    val variants = linkedMapOf<String, CliVariant>()
    var summary = ""
    var usage = ""
    var epilog = ""
    var handler: CliHandler? = null
    var acceptsInputFiles = false
}

internal interface CliDynamicCommands {
    suspend fun execute(context: CliContext): CliResult
    suspend fun discover(context: CliContext): List<Pair<String, String>>
}

internal class CliEngine(
    private val registry: CliCommandRegistry,
    private val dynamic: CliDynamicCommands? = null,
) {
    suspend fun execute(context: CliContext): CliResult {
        val args = context.request.args
        val root = registry.root
        var node = root
        var depth = 0
        while (depth < args.size) {
            node = node.children[args[depth]] ?: break
            depth++
        }
        val path = args.take(depth)
        return try {
            context.withVerifiedCaller {
                val rest = args.drop(depth)
                if (node === root && rest.firstOrNull()?.startsWith('-') == false && dynamic != null) {
                    if (context.request.inputFiles.isNotEmpty()) cliUsage("Input files are only supported by image.")
                    return@withVerifiedCaller dynamic.execute(context)
                }
                if (node.handler == null && rest.firstOrNull()?.startsWith('-') == false) {
                    cliUsage("Unknown command '${rest.first()}'.")
                }
                val parsed = parseCliArguments(rest, node.options, context.request.stdin)
                if (parsed == null || (rest.isEmpty() && node.handler == null)) {
                    val discovered = if (node === root) {
                        dynamic?.discover(context).orEmpty().filterNot { (name, _) -> name in root.children }
                    } else emptyList()
                    return@withVerifiedCaller CliResult.Text(renderHelp(node, path, discovered))
                }
                val variants = node.variants.filterKeys(parsed::flag).values
                if (variants.size > 1) cliUsage("Conflicting command modes.")
                val variant = variants.singleOrNull()
                val handler = variant?.handler ?: node.handler ?: cliUsage("Unknown command.")
                if (context.request.inputFiles.isNotEmpty() && !(variant?.acceptsInputFiles ?: node.acceptsInputFiles)) {
                    cliUsage("Input files are only supported by image.")
                }
                handler(context, parsed)
            }
        } catch (failure: CliUsageException) {
            CliResult.Text("${failure.message}\n${renderHelp(node, path)}", exitCode = 2)
        } catch (failure: BusinessRejected) {
            cliBusinessFailure(failure.code)
        }
    }
}

internal fun cliBusinessFailure(code: BusinessErrorCode): CliResult.Text = CliResult.Text(
    body = "${code.name}\n",
    exitCode = 1,
    status = HttpStatusCode.fromValue(code.status),
)

internal fun renderHelp(
    node: CliCommandNode,
    path: List<String>,
    dynamic: List<Pair<String, String>> = emptyList(),
): String = buildString {
    append("Usage: kodex")
    for (word in path) append(' ').append(word)
    if (node.usage.isNotEmpty()) append(' ').append(node.usage)
    if (node.children.isNotEmpty() || dynamic.isNotEmpty()) append(" <command>")
    if (node.options.isNotEmpty()) append(" [options]")
    appendLine()
    if (node.summary.isNotEmpty()) appendLine(node.summary)
    val commands = node.children.map { (name, child) -> name to child.summary } + dynamic
    if (commands.isNotEmpty()) {
        appendLine()
        appendLine("Commands:")
        for ((name, summary) in commands.sortedBy { it.first }) {
            append("  ").append(name)
            if (summary.isNotEmpty()) append("  ").append(summary)
            appendLine()
        }
    }
    appendLine()
    appendLine("Options:")
    for (option in node.options.values.distinct()) {
        append("  ").append((option.aliases + option.name).joinToString(", "))
        option.value?.let { append(" <").append(it).append('>') }
        if (option.description.isNotEmpty()) append("  ").append(option.description)
        appendLine()
    }
    appendLine("  -h, --help  Show help")
    if (node.epilog.isNotEmpty()) {
        appendLine()
        appendLine(node.epilog)
    }
}

/** Null denotes help; option values and operands after `--` are never treated as help switches. */
internal fun parseCliArguments(args: List<String>, definitions: Map<String, CliOption>, stdin: String?): CliArguments? {
    val operands = mutableListOf<String>()
    val options = linkedMapOf<String, MutableList<String>>()
    var optionsEnabled = true
    var index = 0
    while (index < args.size) {
        val word = args[index++]
        when {
            !optionsEnabled -> operands += word
            word == "--" -> optionsEnabled = false
            word == "-h" || word == "--help" -> return null
            !word.startsWith('-') ||
                word == "-" ||
                word.matches(Regex("-[0-9]+")) ||
                (!word.startsWith("--") && word.matches(Regex("-[A-Za-z0-9_-]{21}"))) -> operands += word
            else -> {
                val name = word.substringBefore('=')
                val option = definitions[name] ?: cliUsage("Unknown option.")
                val values = options.getOrPut(option.name, ::mutableListOf)
                if (!option.repeatable && values.isNotEmpty()) cliUsage("${option.name} cannot be repeated.")
                if (option.value == null) {
                    if ('=' in word) cliUsage("${option.name} does not take a value.")
                    values += ""
                } else {
                    values += if ('=' in word) word.substringAfter('=') else {
                        val next = args.getOrNull(index) ?: cliUsage("${option.name} requires a value.")
                        if (next == "--" || next.substringBefore('=') in definitions) {
                            cliUsage("${option.name} requires a value.")
                        }
                        index++
                        next
                    }
                }
            }
        }
    }
    return CliArguments(operands, options, stdin)
}
