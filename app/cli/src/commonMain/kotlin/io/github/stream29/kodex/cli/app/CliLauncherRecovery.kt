package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.utils.osenvironment.ProcessHandoffStatusException
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.handoffProcess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.files.Path
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.system.exitProcess

internal class CliLauncherRecovery(
    private val arguments: List<String>,
    private val env: (String) -> String? = ::environmentVariable,
    private val handoff: (String, List<String>, Map<String, String?>) -> Int = ::handoffProcess,
    private val reportStatusFailure: (String) -> Unit = { writeCliText("Unable to run Kodex: $it\n", true) },
    private val terminate: (Int) -> Nothing = ::exitProcess,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CliLauncherRecovery>

    /**
     * Hands off to the launcher when recovery is allowed. Returns normally only when
     * handoff was blocked by guards. Pre-start launch failures propagate.
     * Once the child process has started (Windows), this never returns to the caller.
     */
    fun retry(backendUrl: String, extraEnv: Map<String, String?> = emptyMap()) {
        if (env("KODEX_LAUNCHER_RETRIED") == "1" || env("KODEX_NO_AUTO_UPDATE") == "1") return
        val launcher = env("KODEX_LAUNCHER_BIN")?.takeIf(String::isNotBlank) ?: return
        if (!Path(launcher).isAbsolute) return
        val status = try {
            handoff(
                launcher,
                arguments,
                extraEnv + mapOf(
                    "KODEX_LAUNCHER_RETRIED" to "1",
                    "KODEX_LAUNCHER_FORCE_UPDATE" to "1",
                    "KODEX_LAUNCHER_RETRY_BACKEND_URL" to backendUrl,
                ),
            )
        } catch (failure: ProcessHandoffStatusException) {
            try {
                reportStatusFailure(failure.cliDiagnostic())
            } catch (_: Throwable) {
                // Best-effort stderr diagnostic; never return to the caller once the child started.
            }
            terminate(1)
        }
        terminate(status)
    }
}

/** Only wrap probes run before business dispatch, not commands that may already have taken effect. */
internal suspend inline fun <T> withLauncherPreflight(
    backendUrl: String,
    extraEnv: Map<String, String?> = emptyMap(),
    probe: () -> T,
): T = try {
    probe()
} catch (failure: BackendPreflightProtocolMismatch) {
    currentCoroutineContext()[CliLauncherRecovery]?.retry(backendUrl, extraEnv)
    throw failure
}
