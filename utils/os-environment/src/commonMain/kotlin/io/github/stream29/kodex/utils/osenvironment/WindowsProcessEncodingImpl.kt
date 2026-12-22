package io.github.stream29.kodex.utils.osenvironment

@WindowsProcessEncodingApi
public actual fun windowsCommandLine(executable: String, arguments: List<String>): String = buildString {
    appendWindowsArgument(executable)
    for (argument in arguments) {
        append(' ')
        appendWindowsArgument(argument)
    }
}

@WindowsProcessEncodingApi
public actual fun windowsCommandLineArgument(argument: String): String = buildString {
    appendWindowsArgument(argument)
}

private fun StringBuilder.appendWindowsArgument(value: String) {
    if (value.isNotEmpty() && value.none { it.isWhitespace() || it == '"' }) {
        append(value)
        return
    }
    append('"')
    var slashes = 0
    for (character in value) {
        if (character == '\\') {
            slashes++
        } else {
            repeat(if (character == '"') slashes * 2 + 1 else slashes) { append('\\') }
            slashes = 0
            append(character)
        }
    }
    repeat(slashes * 2) { append('\\') }
    append('"')
}

@WindowsProcessEncodingApi
public actual fun windowsEnvironmentBlock(overrides: Map<String, String>, readEntry: (Int) -> String): String =
    encodeWindowsEnvironment(overrides, handoff = false, readEntry)

internal fun handoffWindowsEnvironmentBlock(overrides: Map<String, String?>, readEntry: (Int) -> String): String =
    encodeWindowsEnvironment(overrides, handoff = true, readEntry)

private fun encodeWindowsEnvironment(
    overrides: Map<String, String?>,
    handoff: Boolean,
    readEntry: (Int) -> String,
): String {
    val entries = mutableMapOf<String, Pair<String, String>>()
    fun put(name: String, entry: String) {
        val key = name.lowercase()
        entries[key] = (if (handoff) key else name) to entry
    }

    var offset = 0
    while (true) {
        val entry = readEntry(offset)
        if (entry.isEmpty()) break
        // A leading '=' is part of a hidden drive name such as '=C:'.
        val separator = entry.indexOf('=', startIndex = 1)
        if (separator >= 0) put(entry.substring(0, separator), entry)
        else if (!handoff) put(entry, entry)
        offset += entry.length + 1
    }
    for ((name, value) in overrides) {
        if (value == null) entries.remove(name.lowercase()) else put(name, "$name=$value")
    }
    return entries.values.sortedWith { left, right -> left.first.compareTo(right.first, ignoreCase = !handoff) }
        .joinToString("\u0000", postfix = "\u0000") { it.second }
}
