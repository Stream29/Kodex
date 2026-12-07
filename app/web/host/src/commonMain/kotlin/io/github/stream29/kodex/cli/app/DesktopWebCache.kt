package io.github.stream29.kodex.cli.app

import io.ktor.http.ContentType
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Clock

internal const val DesktopAssetMaxBytes = 64 * 1024 * 1024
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

    suspend fun read(path: String, candidate: DesktopWebCacheEntry): ByteArray? = onDisk {
        val entries = load(origin)
        val entry = entries[path] ?: return@onDisk null
        if (entry.etag != candidate.etag || entry.sha256 != candidate.sha256) return@onDisk null
        val file = blob(origin, entry.sha256)
        val size = fs.metadataOrNull(file)?.size ?: return@onDisk null
        if (size !in 0L..DesktopAssetMaxBytes.toLong()) return@onDisk null
        val bytes = fs.source(file).buffered().use { it.readByteArray() }
        if (desktopAssetSha256(bytes) != entry.sha256) return@onDisk null
        // A failed access-time update does not invalidate verified content.
        runCatching {
            entries[path] = entry.copy(lastAccess = Clock.System.now().toEpochMilliseconds())
            save(origin, entries)
        }
        bytes
    }

    suspend fun store(path: String, entry: DesktopWebCacheEntry, bytes: ByteArray) {
        onDisk {
            val entries = load(origin)
            fs.createDirectories(Path(origin, "blobs"))
            atomicWrite(blob(origin, entry.sha256), bytes)
            entries[path] = entry
            save(origin, entries)
            prune()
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
