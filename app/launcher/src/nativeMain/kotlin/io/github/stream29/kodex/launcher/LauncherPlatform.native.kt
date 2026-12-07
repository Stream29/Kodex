@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_cache_lock
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_cache_unlock
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_make_executable
import io.github.stream29.kodex.launcher.cacheinterop.kodex_launcher_process_exists
import kotlinx.io.files.Path
import platform.posix.fputs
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
