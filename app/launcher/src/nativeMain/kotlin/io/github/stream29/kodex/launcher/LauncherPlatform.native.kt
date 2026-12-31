@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.LauncherDaemonReturnEnvVar
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_cache_lock
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_cache_unlock
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_make_executable
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_process_exists
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_read_regular_file
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_take_return
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.io.files.Path
import platform.posix.fputs
import platform.posix.free
import platform.posix.stderr
import kotlin.native.CpuArchitecture
import kotlin.native.OsFamily
import kotlin.native.Platform

internal actual fun launcherPlatform(): LauncherPlatform {
    val target = when (Platform.osFamily) {
        OsFamily.LINUX -> if (Platform.cpuArchitecture == CpuArchitecture.ARM64) "linux-arm64" else "linux-x64"
        OsFamily.MACOSX -> "macos-arm64"
        OsFamily.WINDOWS -> "windows-x64"
        else -> error("Unsupported Kodex launcher platform.")
    }
    return LauncherPlatform(target, Platform.osFamily == OsFamily.WINDOWS)
}

internal actual fun launcherStderr(message: String) {
    fputs("$message\n", stderr)
}

/** @return The consumed handoff, or null if the launcher inherited no return value. */
internal actual fun takeLauncherDaemonReturn(): String? = memScoped {
    val ok = alloc<IntVar>()
    val raw = kodex_launcher_take_return(LauncherDaemonReturnEnvVar, ok.ptr)
    check(ok.value != 0) { "Could not consume the daemon handoff environment." }
    try {
        raw?.toKString()
    } finally {
        free(raw)
    }
}

internal actual fun launcherReadText(path: Path): String? = memScoped {
    val buffer = ByteArray(MaxLauncherTextBytes)
    val size = alloc<IntVar>()
    val status = buffer.usePinned { pinned ->
        kodex_launcher_read_regular_file(
            path.toString(),
            pinned.addressOf(0),
            MaxLauncherTextBytes,
            size.ptr,
        )
    }
    when (status) {
        0 -> try {
            buffer.decodeToString(startIndex = 0, endIndex = size.value, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            error("Launcher configuration $path is not valid UTF-8.")
        }
        -1 -> null
        -2 -> error("Process file descriptor paths are not supported for launcher configuration: $path.")
        -3 -> error("Launcher configuration must be a regular file: $path.")
        -5 -> error("Launcher configuration is too large.")
        else -> error("Could not read launcher configuration: $path.")
    }
}

internal actual fun makeLauncherCoreExecutable(path: Path) {
    check(kodex_launcher_make_executable(path.toString()) == 0) { "Could not mark $path executable." }
}

internal actual fun launcherProcessExists(pid: Int): Boolean = kodex_launcher_process_exists(pid) != 0

internal actual fun <T> withLauncherCacheLock(path: Path, block: () -> T): T {
    val handle = kodex_launcher_cache_lock(path.toString())
    check(handle != -1L) { "Could not lock launcher cache at $path." }
    try {
        return block()
    } finally {
        kodex_launcher_cache_unlock(handle)
    }
}
