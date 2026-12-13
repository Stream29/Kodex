@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_retry_stdin_begin
import io.github.stream29.kodex.cli.app.logininterop.kodex_retry_stdin_end
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.handoffProcess
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.files.Path
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.system.exitProcess

internal const val CliRetryStdinTty = "KODEX_LAUNCHER_RETRY_STDIN_TTY"

internal class CliLauncherRecovery(
    private val arguments: List<String>,
    private val env: (String) -> String? = ::environmentVariable,
    private val handoff: (String, List<String>, Map<String, String?>) -> Int = ::handoffProcess,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CliLauncherRecovery>

    fun retry(backendUrl: String, stdin: String? = null, tty: Boolean = false): Int? {
        if (env("KODEX_LAUNCHER_RETRIED") == "1" || env("KODEX_NO_AUTO_UPDATE") == "1") return null
        val launcher = env("KODEX_LAUNCHER_BIN")?.takeIf(String::isNotBlank) ?: return null
        if (!Path(launcher).isAbsolute) return null
        fun launch(): Int = handoff(
            launcher, arguments, buildMap {
                put("KODEX_LAUNCHER_RETRIED", "1")
                put("KODEX_LAUNCHER_FORCE_UPDATE", "1")
                put("KODEX_LAUNCHER_RETRY_BACKEND_URL", backendUrl)
                if (stdin != null) put(CliRetryStdinTty, if (tty) "1" else "0")
            },
        )
        return if (stdin == null) launch() else withCliReplayStdin(stdin, ::launch)
    }
}

/** A version rejection is safe to retry, but fd 0 might already be exhausted. */
internal fun <T> withCliReplayStdin(stdin: String, launch: () -> T): T {
    val bytes = stdin.encodeToByteArray()
    val saved = if (bytes.isEmpty()) {
        kodex_retry_stdin_begin(null, 0u.convert())
    } else {
        bytes.usePinned { kodex_retry_stdin_begin(it.addressOf(0), bytes.size.convert()) }
    }
    check(saved >= 0) { "Could not prepare standard input for the updated Kodex." }
    var primary: Throwable? = null
    try {
        return launch()
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        if (kodex_retry_stdin_end(saved) == 0) {
            val failure = IllegalStateException("Could not restore standard input after launcher handoff.")
            if (primary == null) throw failure
            primary.addSuppressed(failure)
        }
    }
}

/** Only wrap probes run before business dispatch, not commands that may already have taken effect. */
internal suspend inline fun <T> withLauncherPreflight(backendUrl: String, probe: () -> T): T = try {
    probe()
} catch (failure: BackendPreflightProtocolMismatch) {
    val status = currentCoroutineContext()[CliLauncherRecovery]?.retry(backendUrl)
    if (status != null) exitProcess(status)
    throw failure
}
