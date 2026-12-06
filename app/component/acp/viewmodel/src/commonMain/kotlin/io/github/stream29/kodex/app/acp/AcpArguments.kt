package io.github.stream29.kodex.app.acp

/** Split a literal argv draft; never expand variables or run a shell. */
internal fun parseAcpArguments(text: String): List<String> = buildList {
    val argument = StringBuilder()
    var quote: Char? = null
    var started = false
    var i = 0
    while (i < text.length) {
        val char = text[i++]
        when {
            char == quote -> quote = null
            quote == null && char.isWhitespace() -> {
                if (started) add(argument.toString())
                argument.clear()
                started = false
            }
            quote == null && (char == '\'' || char == '"') -> {
                quote = char
                started = true
            }
            else -> {
                started = true
                if (char == '\\' && quote != '\'') {
                    val next = requireNotNull(text.getOrNull(i)) { "Arguments end with an incomplete escape." }
                    if (next == '\\' || next == '"' || quote == null && (next == '\'' || next.isWhitespace())) {
                        argument.append(next)
                        i++
                    } else argument.append(char)
                } else argument.append(char)
            }
        }
    }
    require(quote == null) { "Arguments contain an unclosed quote." }
    if (started) add(argument.toString())
}

internal fun formatAcpArguments(args: List<String>): String = args.joinToString(" ") { arg ->
    if (arg.isNotEmpty() && arg.none { it.isWhitespace() || it == '\\' || it == '\'' || it == '"' }) arg
    else "'" + arg.replace("'", "'\\''") + "'"
}
