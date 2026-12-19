package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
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
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CliLauncherRecovery>

    fun retry(backendUrl: String): Int? {
        if (env("KODEX_LAUNCHER_RETRIED") == "1" || env("KODEX_NO_AUTO_UPDATE") == "1") return null
        val launcher = env("KODEX_LAUNCHER_BIN")?.takeIf(String::isNotBlank) ?: return null
        if (!Path(launcher).isAbsolute) return null
        return handoff(
            launcher,
            arguments,
            mapOf(
                "KODEX_LAUNCHER_RETRIED" to "1",
                "KODEX_LAUNCHER_FORCE_UPDATE" to "1",
                "KODEX_LAUNCHER_RETRY_BACKEND_URL" to backendUrl,
            ),
        )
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
