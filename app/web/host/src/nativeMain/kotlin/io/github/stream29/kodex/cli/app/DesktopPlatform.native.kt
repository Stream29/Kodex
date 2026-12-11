@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_install_signals
import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_random
import io.github.stream29.kodex.cli.app.cinterop.kodex_desktop_stop_signal
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.fputs
import platform.posix.stderr

public actual fun newDesktopSecret(): String {
    val bytes = ByteArray(32)
    val result = bytes.usePinned { kodex_desktop_random(it.addressOf(0), bytes.size) }
    check(result == 0) { "OS random source failed." }
    val digits = "0123456789abcdef"
    return buildString(64) {
        bytes.forEach { byte ->
            val n = byte.toInt() and 255
            append(digits[n ushr 4])
            append(digits[n and 15])
        }
    }
}

public actual fun installDesktopSignals() {
    kodex_desktop_install_signals()
}

public actual fun desktopStopSignalReceived(): Boolean = kodex_desktop_stop_signal() != 0

internal actual fun logDesktopDiagnostic(message: String) {
    fputs("Desktop host: $message\n", stderr)
}
