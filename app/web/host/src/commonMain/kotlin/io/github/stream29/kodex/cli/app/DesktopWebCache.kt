@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.ktor.http.ContentType
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.buffered
import kotlinx.io.Sink
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Clock

internal const val DesktopAssetMaxBytes = 64 * 1024 * 1024
internal const val DesktopAssetChunkBytes = 16 * 1024
private const val WebCacheMaxBytes = 256L * 1024 * 1024
private const val MaxMetadataBytes = 4L * 1024 * 1024
private val BlobHash = Regex("[a-f0-9]{64}")
private val OriginHash = Regex("[a-f0-9]{16}")
internal val DesktopEntityTag = Regex("(?:W/)?\"[!#-~]{0,256}\"")
internal val HashedWasm = Regex("""(?:[A-Za-z0-9_-]+[.-])?(?:[0-9a-f]{20}|[0-9a-f]{64})\.wasm""")

internal fun desktopAssetSha256(bytes: ByteArray): String = SHA256().digest(bytes).toHexString()

internal fun desktopWebCacheRoot(): Path {
    val override = environmentVariable("KODEX_CACHE_DIR")?.takeIf { it.isNotBlank() }
    return Path(override?.let(::Path) ?: Path(requireUserHomeDirectory(), ".kodex", "cache"), "web")
}

internal expect suspend fun <T> withDesktopCacheLock(root: Path, block: () -> T): T

internal expect class DesktopFileLease : AutoCloseable {
    override fun close()

    companion object {
        fun tryAcquire(path: Path): DesktopFileLease?
    }
}

internal expect class DesktopAssetReader(path: Path) : AutoCloseable {
    fun read(offset: Int, bytes: ByteArray, count: Int)
    override fun close()
}

internal class VerifiedDesktopAsset(val reader: DesktopAssetReader, val size: Int)

@Serializable
internal data class DesktopWebCacheEntry(
    val etag: String?,
    @SerialName("content_type") val contentType: String,
    @SerialName("file_sha256") val sha256: String,
    val immutable: Boolean,
    @SerialName("last_access_ms") val lastAccess: Long = Clock.System.now().toEpochMilliseconds(),
)

/** A blob belongs to one backend. The root lock serializes metadata and global eviction across CLI processes. */
internal class DesktopWebCache(
    private val root: Path,
    baseUrl: String,
    private val maxBytes: Long = WebCacheMaxBytes,
) {
    private val origin = Path(root, desktopAssetSha256(baseUrl.encodeToByteArray()).take(16))
    private val fs = SystemFileSystem
    private val json = Json { encodeDefaults = true }

    suspend fun lookup(path: String): DesktopWebCacheEntry? = onDisk { load(origin)[path] }

    // Verify via the same open handle served downstream. Eviction may unlink the file after
    // the root lock is released, but it cannot change which file the handle reads.
    suspend fun read(path: String, candidate: DesktopWebCacheEntry): VerifiedDesktopAsset? = onDisk {
        val entries = load(origin)
        val entry = entries[path] ?: return@onDisk null
        if (entry.etag != candidate.etag || entry.sha256 != candidate.sha256) return@onDisk null
        val file = blob(origin, entry.sha256)
        val size = fs.metadataOrNull(file)?.size ?: return@onDisk null
        if (size !in 0L..DesktopAssetMaxBytes.toLong()) return@onDisk null
        val reader = DesktopAssetReader(file)
        var verified = false
        try {
            val hash = SHA256()
            val chunk = ByteArray(DesktopAssetChunkBytes)
            var offset = 0
            while (offset < size) {
                val count = minOf(chunk.size, size.toInt() - offset)
                reader.read(offset, chunk, count)
                hash.update(chunk, 0, count)
                offset += count
            }
            if (hash.digest().toHexString() != entry.sha256) return@onDisk null
            runCatching {
                entries[path] = entry.copy(lastAccess = Clock.System.now().toEpochMilliseconds())
                save(origin, entries)
            }
            verified = true
            VerifiedDesktopAsset(reader, size.toInt())
        } finally {
            if (!verified) reader.close()
        }
    }

    suspend fun stage(): Part = withDesktopCacheLock(root) {
        fs.createDirectories(origin)
        val file = Path(origin, ".part-${newDesktopSecret()}")
        val lease = checkNotNull(DesktopFileLease.tryAcquire(file))
        try {
            Part(file, lease, fs.sink(file).buffered())
        } catch (failure: Throwable) {
            lease.close()
            fs.delete(file, mustExist = false)
            throw failure
        }
    }

    inner class Part(private val file: Path, private val lease: DesktopFileLease, val sink: Sink) : AutoCloseable {
        private var writing = true
        private var promoted = false

        fun openReader(): DesktopAssetReader = DesktopAssetReader(file)

        suspend fun publish(path: String, entry: DesktopWebCacheEntry) = withDesktopCacheLock(root) {
            finishWriting()
            val entries = load(origin)
            fs.createDirectories(Path(origin, "blobs"))
            fs.atomicMove(file, blob(origin, entry.sha256))
            promoted = true
            entries[path] = entry
            save(origin, entries)
            prune()
        }

        private fun finishWriting() {
            if (!writing) return
            writing = false
            try {
                sink.close()
            } finally {
                lease.close()
            }
        }

        override fun close() {
            try {
                finishWriting()
            } finally {
                if (!promoted) fs.delete(file, mustExist = false)
            }
        }
    }

    private suspend fun <T> onDisk(block: () -> T): T? = try {
        withDesktopCacheLock(root, block)
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    private fun load(dir: Path): MutableMap<String, DesktopWebCacheEntry> {
        val meta = Path(dir, "meta.json")
        val size = fs.metadataOrNull(meta)?.size ?: return mutableMapOf()
        if (size !in 1..MaxMetadataBytes) return mutableMapOf()
        return runCatching {
            val text = fs.source(meta).buffered().use { it.readByteArray().decodeToString() }
            json.decodeFromString<Map<String, DesktopWebCacheEntry>>(text)
                .filter { (path, entry) ->
                    frontendAssetPath(path) && BlobHash.matches(entry.sha256) &&
                        (entry.etag == null || DesktopEntityTag.matches(entry.etag)) &&
                        runCatching { ContentType.parse(entry.contentType) }.isSuccess
                }.toMutableMap()
        }.getOrElse { mutableMapOf() }
    }

    private fun save(dir: Path, entries: Map<String, DesktopWebCacheEntry>) =
        atomicWrite(Path(dir, "meta.json"), json.encodeToString(entries).encodeToByteArray())

    private fun blob(dir: Path, sha256: String) = Path(dir, "blobs", sha256)

    private fun atomicWrite(target: Path, bytes: ByteArray) {
        val temp = Path(checkNotNull(target.parent), ".tmp-${newDesktopSecret()}")
        try {
            fs.sink(temp).buffered().use { it.write(bytes) }
            fs.atomicMove(temp, target)
        } finally {
            fs.delete(temp, mustExist = false)
        }
    }

    private class StoredBlob(val origin: Path, val path: Path, val size: Long, val lastAccess: Long)

    private fun prune() {
        val indexes = fs.list(root).filter {
            OriginHash.matches(it.name) && fs.metadataOrNull(it)?.isDirectory == true
        }.associateWith(::load)
        val stored = mutableListOf<StoredBlob>()
        fun removeTemps(dir: Path) {
            for (path in fs.list(dir)) if (path.name.startsWith(".tmp-")) fs.delete(path, mustExist = false)
        }
        for ((dir, entries) in indexes) {
            removeTemps(dir)
            for (path in fs.list(dir)) {
                if (path.name.startsWith(".part-")) {
                    // An active download can belong to another process and run for any duration.
                    runCatching { DesktopFileLease.tryAcquire(path) }.getOrNull()?.use {
                        fs.delete(path, mustExist = false)
                    }
                }
            }
            val latest = entries.values.groupBy { it.sha256 }.mapValues { (_, refs) -> refs.maxOf { it.lastAccess } }
            val blobs = Path(dir, "blobs")
            if (!fs.exists(blobs)) continue
            removeTemps(blobs)
            for (path in fs.list(blobs)) {
                if (!BlobHash.matches(path.name)) continue
                val size = fs.metadataOrNull(path)?.size ?: continue
                val accessed = latest[path.name]
                if (accessed == null) fs.delete(path, mustExist = false)
                else stored += StoredBlob(dir, path, size, accessed)
            }
        }
        var total = stored.sumOf { it.size }
        val changed = mutableSetOf<Path>()
        for (old in stored.sortedBy { it.lastAccess }) {
            if (total <= maxBytes) break
            fs.delete(old.path, mustExist = false)
            total -= old.size
            indexes.getValue(old.origin).values.removeAll { it.sha256 == old.path.name }
            changed += old.origin
        }
        for (dir in changed) save(dir, indexes.getValue(dir))
    }
}
