@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.io.files.Path
import platform.posix.X_OK
import platform.posix.access
import platform.posix.free
import platform.posix.mkdtemp
import platform.posix.realpath

internal actual val shellIoDispatcher: CoroutineDispatcher
    get() = Dispatchers.IO

internal actual fun executableRealPath(path: String): String? {
    if (access(path, X_OK) != 0 || !Path(path).isRegularFileForShellResolution()) return null
    val resolved = realpath(path, null) ?: return null
    return try {
        resolved.toKString()
    } finally {
        free(resolved)
    }
}

internal actual fun createPrivateShellDirectory(): Path = memScoped {
    val base = environmentVariable("TMPDIR")?.takeIf { it.startsWith('/') } ?: "/tmp"
    val template = Path(base, "kodex-shell-XXXXXX").toString().cstr.getPointer(this)
    Path(mkdtemp(template)?.toKString() ?: throw ProcessException("Cannot create private shell script directory."))
}
