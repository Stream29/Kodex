package io.github.stream29.kodex.utils.osenvironment

/** Pure encodings for process adapters, not shell syntax or host OS detection. */
@RequiresOptIn
public annotation class WindowsProcessEncodingApi

/** Replaces only `/` in a Windows executable or directory path. Does not validate or terminate it. */
@WindowsProcessEncodingApi
@Suppress("NOTHING_TO_INLINE")
public inline fun String.windowsProcessPath(): String = replace('/', '\\')

/**
 * Encodes the chosen [executable] and literal [arguments] as ordinary Windows argv.
 * Pass stable, NUL-free values, not a shell command tail. No path conversion or validation
 * is performed. The result has no terminator; give CreateProcessW a writable wide copy.
 */
@WindowsProcessEncodingApi
public expect fun windowsCommandLine(executable: String, arguments: List<String>): String

/**
 * Encodes one literal [argument] as ordinary Windows argv using MSVCRT quoting rules.
 * Pass a stable, NUL-free value, not a pre-quoted shell command tail. No path conversion
 * or validation is performed.
 */
@WindowsProcessEncodingApi
public expect fun windowsCommandLineArgument(argument: String): String

/**
 * Overlays stable, validated [overrides] on an inherited Windows environment, matching
 * names case-insensitively. For no overrides, inherit directly instead of reading a block.
 * [readEntry] synchronously reads one string without its NUL at a UTF-16 code-unit offset
 * from the start of a live block, returning an empty string at the end. It is not retained.
 * The result includes one trailing NUL; wide-string conversion must append the second.
 *
 * @throws Throwable if [readEntry] fails; the caller still owns the inherited block.
 */
@WindowsProcessEncodingApi
public expect fun windowsEnvironmentBlock(overrides: Map<String, String>, readEntry: (Int) -> String): String
