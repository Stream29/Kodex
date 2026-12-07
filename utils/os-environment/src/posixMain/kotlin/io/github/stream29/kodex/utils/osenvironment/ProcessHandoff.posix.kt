@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.osenvironment

import kotlinx.cinterop.*
import platform.posix.*

internal fun canonicalExecutablePath(path: String): String? {
    val resolved = realpath(path, null) ?: return null
    return try {
        resolved.toKString()
    } finally {
        free(resolved)
    }
}

public actual fun handoffProcess(executable: String, arguments: List<String>, environment: Map<String, String?>): Int = memScoped {
    val words = listOf(executable) + arguments
    val argv = allocArray<CPointerVar<ByteVar>>(words.size + 1)
    words.forEachIndexed { index, word -> argv[index] = word.cstr.getPointer(this) }
    argv[words.size] = null
    val original = environment.keys.associateWith(::environmentVariable)
    fun set(name: String, value: String?): Int = if (value == null) unsetenv(name) else setenv(name, value, 1)
    try {
        for ((name, value) in environment) {
            if (set(name, value) != 0) throw ProcessHandoffException(errno)
        }
        execv(executable, argv)
        throw ProcessHandoffException(errno)
    } finally {
        for ((name, value) in original) set(name, value)
    }
}
