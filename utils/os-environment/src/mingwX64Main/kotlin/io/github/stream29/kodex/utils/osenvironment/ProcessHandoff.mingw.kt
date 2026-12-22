@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.osenvironment

import kotlinx.cinterop.*
import platform.posix.memset
import platform.windows.*

public actual fun currentNativeExecutablePath(): String? = memScoped {
    val capacity = 32768u
    val path = allocArray<UShortVar>(capacity.toInt())
    val length = GetModuleFileNameW(null, path, capacity)
    if (length in 1u until capacity) path.toKStringFromUtf16() else null
}

public actual fun handoffProcess(executable: String, arguments: List<String>, environment: Map<String, String?>): Int = memScoped {
    val path = executable.replace('/', '\\')
    val commandLine = (listOf(path) + arguments).joinToString(" ", transform = ::quoteWindowsArgument)
    val startup = alloc<STARTUPINFOW>().apply {
        memset(ptr, 0, sizeOf<STARTUPINFOW>().convert())
        cb = sizeOf<STARTUPINFOW>().toUInt()
        dwFlags = STARTF_USESTDHANDLES.toUInt()
        hStdInput = GetStdHandle(STD_INPUT_HANDLE)
        hStdOutput = GetStdHandle(STD_OUTPUT_HANDLE)
        hStdError = GetStdHandle(STD_ERROR_HANDLE)
    }
    val child = alloc<PROCESS_INFORMATION>()
    val environmentBlock = if (environment.isEmpty()) null else buildEnvironmentBlock(environment).wcstr.ptr
    if (CreateProcessW(
            path, commandLine.wcstr.ptr, null, null, TRUE,
            CREATE_UNICODE_ENVIRONMENT.toUInt(), environmentBlock, null, startup.ptr, child.ptr,
        ) == 0
    ) {
        throw ProcessHandoffException(GetLastError().toInt())
    }
    CloseHandle(child.hThread)
    try {
        if (WaitForSingleObject(child.hProcess, INFINITE) != WAIT_OBJECT_0) {
            val error = GetLastError()
            throw ProcessHandoffStatusException(error.toInt(), "Could not wait for Kodex (OS error $error).")
        }
        val exitCode = alloc<DWORDVar>()
        if (GetExitCodeProcess(child.hProcess, exitCode.ptr) == 0) {
            val error = GetLastError()
            throw ProcessHandoffStatusException(error.toInt(), "Could not read Kodex exit code (OS error $error).")
        }
        exitCode.value.toInt()
    } finally {
        CloseHandle(child.hProcess)
    }
}

private fun buildEnvironmentBlock(overrides: Map<String, String?>): String {
    val block = GetEnvironmentStringsW() ?: error("Could not read inherited Windows environment.")
    val entries = mutableMapOf<String, String>()
    try {
        var cursor = block
        while (cursor[0] != 0.toUShort()) {
            val entry = cursor.toKStringFromUtf16()
            val keyEnd = entry.indexOf('=', if (entry.startsWith('=')) 1 else 0)
            if (keyEnd > 0) entries[entry.substring(0, keyEnd).lowercase()] = entry
            cursor = (cursor + entry.length + 1)!!
        }
    } finally {
        FreeEnvironmentStringsW(block)
    }
    for ((name, value) in overrides) {
        if (value == null) entries.remove(name.lowercase()) else entries[name.lowercase()] = "$name=$value"
    }
    // wcstr appends the second NUL that terminates the environment block.
    return entries.entries.sortedBy { it.key }.joinToString("\u0000", postfix = "\u0000") { it.value }
}

private fun quoteWindowsArgument(value: String): String =
    if (value.isNotEmpty() && value.none { it.isWhitespace() || it == '"' }) value else buildString {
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
