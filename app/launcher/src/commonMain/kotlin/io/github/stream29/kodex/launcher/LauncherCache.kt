@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.EnvironmentCliCore
import io.github.stream29.kodex.utils.osenvironment.processId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal val LauncherJson = Json { ignoreUnknownKeys = true }
internal val Sha256Pattern = Regex("[0-9a-f]{64}")
internal fun launcherSha256(bytes: ByteArray): String = SHA256().digest(bytes).toHexString()
internal fun originHash(url: String): String = launcherSha256(url.encodeToByteArray()).take(16)

internal class CoreDownloadFailure(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

@Serializable
internal data class BackendCore(
    @SerialName("backend_url") val backendUrl: String,
    @SerialName("core_sha256") val sha256: String,
    @SerialName("manifest_etag") val etag: String?,
    val version: String,
    @SerialName("business_protocol") val businessProtocol: String,
    @SerialName("updated_at_ms") val updatedAt: Long,
    val size: Long,
) {
    val origin: String get() = originHash(backendUrl)
}

internal class LauncherCache(val root: Path, private val executableName: String) {
    private val fs = SystemFileSystem
    private val bins = Path(root, "bin")
    private val backends = Path(root, "backends")

    fun binary(sha: String): Path = Path(bins, sha, executableName)

    fun cached(url: String?): BackendCore? =
        if (url == null) mappings().filter(::hasBinary).maxByOrNull { it.updatedAt }
        else readMapping(mappingPath(originHash(url)))?.takeIf { it.backendUrl == url && hasBinary(it) }

    fun hasBinary(core: BackendCore): Boolean = hasBinary(core.sha256, core.size)

    private fun hasBinary(sha: String, size: Long): Boolean =
        fs.metadataOrNull(binary(sha))?.let { it.isRegularFile && it.size == size } ?: false

    /** Download outside the cache lock. Only binary and pointer publication need to be serialized with GC. */
    suspend fun publish(
        core: EnvironmentCliCore,
        entry: BackendCore,
        download: suspend (consume: (ByteArray, Int) -> Unit) -> Unit,
    ): BackendCore {
        var temp: Path? = null
        try {
            if (!hasBinary(core.sha256, core.size)) {
                val directory = checkNotNull(binary(core.sha256).parent)
                fs.createDirectories(directory)
                val stage = temporary(directory, "kodex-core")
                temp = stage
                val digest = SHA256()
                var size = 0L
                // Report a transport/decoder failure only after a successful local close. A failed
                // sink must never be mistaken for a network error, even if the client wraps it.
                val downloadFailure = fs.sink(stage).buffered().use { output ->
                    var localFailure: Exception? = null
                    try {
                        download { chunk, count ->
                            size += count
                            check(size <= core.size) { "Downloaded core exceeds manifest size." }
                            try {
                                digest.update(chunk, 0, count)
                                output.write(chunk, 0, count)
                            } catch (failure: Exception) {
                                localFailure = failure
                                throw failure
                            }
                        }
                        null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        localFailure?.let { throw it }
                        CoreDownloadFailure(failure.message ?: "Core download failed.", failure)
                    }
                }
                if (downloadFailure != null) throw downloadFailure
                if (size != core.size) throw CoreDownloadFailure("Downloaded core size does not match the manifest.")
                if (digest.digest().toHexString() != core.sha256) {
                    throw CoreDownloadFailure("Downloaded core SHA-256 does not match the manifest.")
                }
                makeLauncherCoreExecutable(stage)
            }
            currentCoroutineContext().ensureActive()
            return locked {
                val existing = readMapping(mappingPath(entry.origin))
                if (!hasBinary(core.sha256, core.size)) {
                    val verified = checkNotNull(temp) { "Cached core was concurrently removed; retry the update." }
                    fs.atomicMove(verified, binary(core.sha256))
                }
                if (existing != entry) writeMapping(entry, existing)
                prune()
                entry
            }
        } catch (failure: CoreDownloadFailure) {
            // A failed cleanup is a storage error, not permission to start a second stage.
            temp?.let { fs.delete(it, mustExist = false) }
            temp = null
            throw failure
        } finally {
            temp?.let(::bestEffortDelete)
        }
    }

    fun rollback(failed: BackendCore, previous: BackendCore) = locked {
        if (readMapping(mappingPath(failed.origin)) == failed && hasBinary(previous)) {
            writeMapping(previous, failed)
        }
    }

    fun versions(): List<String> = children(bins)
        .map { it.name }
        .filter { Sha256Pattern.matches(it) && fs.metadataOrNull(binary(it))?.isRegularFile == true }
        .sorted()

    fun clean() {
        if (fs.exists(root)) locked { prune() }
    }

    private fun mappings(): List<BackendCore> = children(backends).mapNotNull(::readMapping)
    private fun mappingPath(hash: String) = Path(backends, "$hash.json")

    private fun readMapping(path: Path): BackendCore? {
        if (!BackendFilePattern.matches(path.name)) return null
        return runCatching {
            launcherReadText(path)?.let { LauncherJson.decodeFromString<BackendCore>(it) }?.takeIf {
                Sha256Pattern.matches(it.sha256) && it.size in 1..MaxCoreBytes && path.name == "${it.origin}.json"
            }
        }.getOrNull()
    }

    private fun writeMapping(entry: BackendCore, retired: BackendCore?) {
        fs.createDirectories(backends)
        val temp = temporary(backends, "backend")
        try {
            fs.sink(temp).buffered().use { it.writeString(LauncherJson.encodeToString(entry)) }
            if (retired != null && retired.sha256 != entry.sha256) touch(retired.sha256)
            touch(entry.sha256)
            fs.atomicMove(temp, mappingPath(entry.origin))
        } finally {
            bestEffortDelete(temp)
        }
    }

    private fun touch(sha: String) {
        if (fs.exists(binary(sha))) {
            fs.sink(usagePath(sha)).buffered().use { it.writeString(Clock.System.now().toEpochMilliseconds().toString()) }
        }
    }

    private fun usagePath(sha: String) = Path(bins, sha, ".last-used")

    private fun prune() {
        discardInterruptedWrites(backends, BackendTemporary)
        for (directory in children(bins).filter { Sha256Pattern.matches(it.name) }) {
            discardInterruptedWrites(directory, CoreTemporary)
        }
        val referenced = mappings().mapTo(mutableSetOf()) { it.sha256 }
        val history = versions().filter { it !in referenced }.map { sha ->
            sha to (runCatching { launcherReadText(usagePath(sha))?.toLongOrNull() }.getOrNull() ?: 0L)
        }.sortedByDescending { it.second }
        for ((sha, _) in history.drop(3)) {
            val core = binary(sha)
            bestEffortDelete(core)
            if (!fs.exists(core)) {
                bestEffortDelete(usagePath(sha))
                core.parent?.let(::bestEffortDelete)
            }
        }
    }

    private fun discardInterruptedWrites(directory: Path, names: Regex) {
        if (fs.metadataOrNull(directory)?.isDirectory != true) return
        for (path in children(directory)) {
            val pid = names.matchEntire(path.name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (pid > 0 && !launcherProcessExists(pid)) bestEffortDelete(path)
        }
    }

    private fun children(path: Path): Collection<Path> = if (fs.exists(path)) fs.list(path) else emptyList()

    private fun bestEffortDelete(path: Path) {
        runCatching { fs.delete(path, mustExist = false) }
    }

    private fun <T> locked(block: () -> T): T {
        fs.createDirectories(root)
        return withLauncherCacheLock(Path(root, ".launcher.lock"), block)
    }

    private companion object {
        val BackendFilePattern = Regex("[0-9a-f]{16}\\.json")
        val CoreTemporary = Regex("\\.kodex-core\\.tmp\\.([0-9]+)\\.[0-9a-f]{32}")
        val BackendTemporary = Regex("\\.backend\\.tmp\\.([0-9]+)\\.[0-9a-f]{32}")
    }
}

private fun temporary(directory: Path, kind: String): Path =
    Path(directory, ".$kind.tmp.${processId()}.${Uuid.random().toHexString()}")

internal const val MaxLauncherTextBytes: Int = 128 * 1024

internal expect fun launcherReadText(path: Path): String?

internal expect fun makeLauncherCoreExecutable(path: Path)
internal expect fun launcherProcessExists(pid: Int): Boolean
internal expect fun <T> withLauncherCacheLock(path: Path, block: () -> T): T
