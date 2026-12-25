package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.serialization.Serializable
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal sealed interface DaemonInstanceLockResult {
    class Acquired(val handle: DaemonInstanceLockHandle) : DaemonInstanceLockResult
    class AlreadyHeld(val path: Path) : DaemonInstanceLockResult
    class Failed(val path: Path?, val cause: String) : DaemonInstanceLockResult
}

@Serializable
internal class DaemonProcessStatus private constructor(val state: String, val reason: String?) {
    companion object {
        val Running = DaemonProcessStatus("running", null)
        val NotRunning = DaemonProcessStatus("not_running", null)
        val NoTarget = DaemonProcessStatus("not_applicable", "no_target")
        fun unknown(reason: String) = DaemonProcessStatus("unknown", reason)
    }
}

@OptIn(ExperimentalAtomicApi::class)
internal class DaemonInstanceLockHandle(release: () -> Unit) : AutoCloseable {
    private val releaseOnce = AtomicReference<(() -> Unit)?>(release)

    override fun close() {
        // Never unlink the file: a new inode would let two owners lock the same target.
        releaseOnce.exchange(null)?.invoke()
    }
}

internal object DaemonInstanceLock {
    /** Takes the already normalized endpoint. Resolving the path must not create any entries. */
    fun pathFor(
        httpBaseUrl: String,
        environmentId: String,
        env: (String) -> String?,
        osPlatform: OsPlatform = currentOsPlatform(),
        homeDirectory: () -> Path? = ::userHomeDirectory,
    ): Path? {
        val windows = osPlatform == OsPlatform.Windows
        val home = env(if (windows) "USERPROFILE" else "HOME")?.takeIf(String::isNotBlank)
            ?: env(if (windows) "HOME" else "USERPROFILE")?.takeIf(String::isNotBlank)
            ?: homeDirectory()?.toString()
            ?: return null
        if ('\u0000' in home || !Path(home).isAbsolute) return null

        val urlSize = httpBaseUrl.encodeToByteArray().size
        val idSize = environmentId.encodeToByteArray().size
        val key = "$urlSize:$httpBaseUrl:$idSize:$environmentId".encodeToByteArray()
        val digest = SHA256().digest(key).toHexString().take(32)
        return Path(home, ".kodex", ".locks", "client-agent", "daemon-$digest.lock")
    }

    /** Even a momentary shared lock could prevent a real start. Only inspect existing owners. */
    suspend fun probe(httpBaseUrl: String, environmentId: String, env: (String) -> String?): DaemonProcessStatus {
        val path = pathFor(httpBaseUrl, environmentId, env) ?: return DaemonProcessStatus.unknown("home_unavailable")
        return withContext(Dispatchers.IO) { probeDaemonInstance(path) }
    }

    suspend fun acquire(config: ClientAgentConfig, env: (String) -> String?): DaemonInstanceLockResult {
        var path: Path? = null
        return try {
            path = pathFor(config.endpoint.httpBaseUrl, config.environmentId.value, env)
                ?: return DaemonInstanceLockResult.Failed(null, "An absolute user home without NUL characters is required")
            SystemCoroutineFileSystem.createDirectories(checkNotNull(path.parent))
            // Do not cross a cancellable dispatcher boundary with an acquired handle.
            tryLockDaemonInstance(path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            DaemonInstanceLockResult.Failed(path, failure.safeClientAgentCause(listOf(config.token)))
        }
    }
}

internal expect fun tryLockDaemonInstance(path: Path): DaemonInstanceLockResult
internal expect fun probeDaemonInstance(path: Path): DaemonProcessStatus
