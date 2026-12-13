@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import platform.posix.EINTR
import platform.posix.ELOOP
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_DIRECTORY
import platform.posix.O_EXCL
import platform.posix.O_NOFOLLOW
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.close
import platform.posix.errno
import platform.posix.fchmod
import platform.posix.fstat
import platform.posix.fsync
import platform.posix.open
import platform.posix.read
import platform.posix.rename
import platform.posix.stat
import platform.posix.unlink
import platform.posix.write

private const val FlatKey = "127.0.0.1_$LinuxChromeLaunchRoute"
private val NestedPath = FlatKey.split('.')
private val JsonInteger = Regex("-?(0|[1-9][0-9]*)")
private const val MaxChromePreferencesBytes = 16 * 1024 * 1024
private const val PrivateFileMode = 0x180 // 0600

/** Chrome writes this application's placement by dotted path but reads it by literal key. */
internal fun migrateLinuxChromeWindowPlacement(root: JsonObject): JsonObject? {
    val browser = root["browser"] as? JsonObject ?: return null
    val placements = browser["app_window_placement"] as? JsonObject ?: return null
    var leaf: JsonElement = placements
    for (key in NestedPath) {
        leaf = (leaf as? JsonObject)?.get(key) ?: return null
    }
    if (!isValidChromeWindowPlacement(leaf)) return null

    val updated = placements.withoutNestedPlacement(0)
    updated[FlatKey] = leaf
    return root.replacing("browser", browser.replacing("app_window_placement", JsonObject(updated)))
}

private fun JsonObject.withoutNestedPlacement(depth: Int): MutableMap<String, JsonElement> {
    val key = NestedPath[depth]
    val updated = toMutableMap()
    if (depth == NestedPath.lastIndex) {
        updated.remove(key)
    } else {
        // The lookup already established that every ancestor is an object.
        val child = (getValue(key) as JsonObject).withoutNestedPlacement(depth + 1)
        if (child.isEmpty()) updated.remove(key) else updated[key] = JsonObject(child)
    }
    return updated
}

private fun JsonObject.replacing(key: String, value: JsonElement): JsonObject =
    JsonObject(toMutableMap().apply { put(key, value) })

private fun isValidChromeWindowPlacement(leaf: JsonElement): Boolean {
    val fields = leaf as? JsonObject ?: return false
    fun literal(key: String): String? = (fields[key] as? JsonPrimitive)?.takeUnless { it.isString }?.content
    fun integer(key: String): Int? = literal(key)?.takeIf(JsonInteger::matches)?.toIntOrNull()
    val left = integer("left") ?: return false
    val top = integer("top") ?: return false
    val right = integer("right") ?: return false
    val bottom = integer("bottom") ?: return false
    val maximized = literal("maximized")
    return right > left && bottom > top && (maximized == "true" || maximized == "false")
}

internal suspend fun repairLinuxChromeWindowPlacement(
    profile: Path,
    reportFailure: (String) -> Unit = ::logDesktopDiagnostic,
) {
    withContext(Dispatchers.IO) {
        try {
            val defaultDir = Path(profile, "Default")
            val preferencesPath = Path(defaultDir, "Preferences").toString()
            val bytes = readChromePreferences(preferencesPath) ?: return@withContext
            val root = DesktopDiagnosticJson.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
                as? JsonObject ?: error("Expected a Chrome Preferences JSON object.")
            val migrated = migrateLinuxChromeWindowPlacement(root) ?: return@withContext
            val replacement = migrated.toString().encodeToByteArray()
            ensureActive()
            replaceChromePreferences(defaultDir, preferencesPath, replacement)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reportFailure("Could not sync Linux Chrome window placement: ${failure.desktopDiagnostic()}")
        }
    }
}

private fun readChromePreferences(path: String): ByteArray? {
    // Nonblocking open lets fstat reject a FIFO even if no writer has opened it.
    val fd = open(path, O_RDONLY or O_NOFOLLOW or O_CLOEXEC or O_NONBLOCK)
    if (fd < 0) {
        when (val code = errno) {
            ENOENT, ENOTDIR -> return null
            ELOOP -> error("Chrome Preferences is a symbolic link.")
            else -> posixFailure("open Chrome Preferences", code)
        }
    }
    try {
        memScoped {
            val attributes = alloc<stat>()
            if (fstat(fd, attributes.ptr) != 0) posixFailure("stat Chrome Preferences")
            check(attributes.st_mode.toLong() and S_IFMT.toLong() == S_IFREG.toLong()) {
                "Chrome Preferences is not a regular file."
            }
            check(attributes.st_size <= MaxChromePreferencesBytes) { "Chrome Preferences exceeds 16 MiB." }
        }
        val buffer = Buffer()
        val chunk = ByteArray(8192)
        chunk.usePinned { pinned ->
            while (true) {
                // Read one extra byte at the limit to detect concurrent growth.
                val requested = minOf(chunk.size.toLong(), MaxChromePreferencesBytes + 1L - buffer.size)
                val count = read(fd, pinned.addressOf(0), requested.toULong())
                if (count == 0L) break
                if (count < 0L) {
                    val code = errno
                    if (code == EINTR) continue
                    posixFailure("read Chrome Preferences", code)
                }
                check(buffer.size + count <= MaxChromePreferencesBytes) { "Chrome Preferences exceeds 16 MiB." }
                buffer.write(chunk, endIndex = count.toInt())
            }
        }
        return buffer.readByteArray()
    } finally {
        close(fd)
    }
}

private fun replaceChromePreferences(defaultDir: Path, destination: String, bytes: ByteArray) {
    val temp = Path(defaultDir, ".Preferences.kodex-${newDesktopSecret()}.tmp").toString()
    val fd = open(temp, O_WRONLY or O_CREAT or O_EXCL or O_NOFOLLOW or O_CLOEXEC, PrivateFileMode)
    if (fd < 0) posixFailure("create temporary Chrome Preferences")
    var replaced = false
    try {
        var synced = false
        try {
            bytes.usePinned { pinned ->
                var offset = 0
                while (offset < bytes.size) {
                    val count = write(fd, pinned.addressOf(offset), (bytes.size - offset).toULong())
                    if (count < 0L) {
                        val code = errno
                        if (code == EINTR) continue
                        posixFailure("write temporary Chrome Preferences", code)
                    }
                    check(count > 0L) { "Writing temporary Chrome Preferences made no progress." }
                    offset += count.toInt()
                }
            }
            if (fchmod(fd, PrivateFileMode.toUInt()) != 0) posixFailure("set Chrome Preferences permissions")
            if (fsync(fd) != 0) posixFailure("sync temporary Chrome Preferences")
            synced = true
        } finally {
            // On Linux close releases the descriptor even on EINTR. Do not retry it.
            if (close(fd) != 0 && synced) posixFailure("close temporary Chrome Preferences")
        }
        if (rename(temp, destination) != 0) posixFailure("replace Chrome Preferences")
        replaced = true
    } finally {
        if (!replaced) unlink(temp)
    }

    val dirFd = open(defaultDir.toString(), O_RDONLY or O_DIRECTORY or O_CLOEXEC)
    if (dirFd >= 0) {
        try {
            fsync(dirFd)
        } finally {
            close(dirFd)
        }
    }
}

private fun posixFailure(operation: String, code: Int = errno): Nothing = error("Cannot $operation (errno $code).")
