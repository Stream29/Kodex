package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.kotlinxiocoroutines.FileFingerprint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.HostShellDiscovery
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.FileNotFoundException
import kotlinx.io.files.Path

internal fun CoroutineScope.virtualFileDaemon(
    config: ClientAgentConfig,
    executor: ClientAgentExecutor,
): ClientAgentDaemon = ClientAgentDaemon(
    parentScope = this,
    config = config,
    suppliedExecutor = executor,
    suppliedHttpClient = null,
    protocolVersion = TestDaemonProtocolVersion,
    // The handshake resolves home before the virtual executor runs. A Windows host's
    // drive-qualified home would be interpreted as a relative path by a Linux daemon.
    env = { if (it == "KODEX_HOME") "/${config.environmentId.value}/.kodex" else null },
    probeHostShells = { HostShellDiscovery(emptyList(), null) },
)

/**
 * Test-only sandboxed [CoroutineFileSystem] mapping logical OS paths onto an isolated host directory
 * with platform-accurate case sensitivity.
 */
internal class VirtualRootCoroutineFileSystem(
    private val root: Path,
    private val platform: OsPlatform,
    private val delegate: CoroutineFileSystem = SystemCoroutineFileSystem,
) : CoroutineFileSystem {
    private data class LocatedPath(
        val hostPath: Path,
        val virtualPath: Path,
        val exists: Boolean,
    )

    suspend fun toHostPath(path: Path): Path {
        val located = locate(path)
        if (!located.exists) throw FileNotFoundException("Virtual path does not exist: $path")
        return located.hostPath
    }

    override suspend fun exists(path: Path): Boolean = locate(path).exists

    override suspend fun delete(path: Path, mustExist: Boolean) {
        val located = locate(path)
        if (!located.exists) {
            if (mustExist) throw FileNotFoundException("Virtual path does not exist: $path")
            return
        }
        delegate.delete(located.hostPath, mustExist)
    }

    override suspend fun createDirectories(path: Path, mustCreate: Boolean) {
        delegate.createDirectories(locate(path).hostPath, mustCreate)
    }

    override suspend fun atomicMove(source: Path, destination: Path) {
        val src = locate(source)
        if (!src.exists) throw FileNotFoundException("Virtual path does not exist: $source")
        delegate.atomicMove(src.hostPath, locate(destination).hostPath)
    }

    override suspend fun metadataOrNull(path: Path): FileMetadata? {
        val located = locate(path)
        return if (located.exists) delegate.metadataOrNull(located.hostPath) else null
    }

    override suspend fun fingerprintOrNull(path: Path): FileFingerprint? {
        val located = locate(path)
        return if (located.exists) delegate.fingerprintOrNull(located.hostPath) else null
    }

    override suspend fun resolve(path: Path): Path {
        val located = locate(path)
        if (!located.exists) throw FileNotFoundException("Virtual path does not exist: $path")
        return located.virtualPath
    }

    override suspend fun list(directory: Path): Collection<Path> {
        val located = locate(directory)
        if (!located.exists) throw FileNotFoundException("Virtual directory does not exist: $directory")
        return delegate.list(located.hostPath).map { child -> Path(located.virtualPath, child.name) }
    }

    override suspend fun <R> useSource(path: Path, block: suspend (CoroutineRawSource) -> R): R {
        val located = locate(path)
        if (!located.exists) throw FileNotFoundException("Virtual path does not exist: $path")
        return delegate.useSource(located.hostPath, block)
    }

    override suspend fun <R> useSink(
        path: Path,
        append: Boolean,
        mustCreate: Boolean,
        block: suspend (CoroutineRawSink) -> R,
    ): R = delegate.useSink(locate(path).hostPath, append, mustCreate, block)

    private suspend fun locate(path: Path): LocatedPath {
        val resolvedRoot = delegate.resolve(root)
        val (drivePrefix, rawSegments) = splitSegments(path.toString())
        val collapsed = mutableListOf<String>()
        for (segment in rawSegments) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (collapsed.isNotEmpty()) collapsed.removeAt(collapsed.lastIndex)
                else -> collapsed += segment
            }
        }
        val physicalSegments = buildList {
            if (drivePrefix != null) add(drivePrefix.first().uppercaseChar().toString())
            addAll(collapsed)
        }
        var current = resolvedRoot
        var allMatched = delegate.metadataOrNull(current)?.isDirectory == true
        val matchedLogical = mutableListOf<String>()
        for ((index, segment) in physicalSegments.withIndex()) {
            val isDriveSlot = drivePrefix != null && index == 0
            val matchedChild = if (allMatched && delegate.metadataOrNull(current)?.isDirectory == true) {
                delegate.list(current).firstOrNull { child ->
                    if (platform == OsPlatform.Windows) {
                        child.name.equals(segment, ignoreCase = true)
                    } else {
                        child.name == segment
                    }
                }
            } else {
                null
            }
            if (matchedChild == null) allMatched = false
            current = matchedChild ?: Path(current, segment)
            if (!isDriveSlot) matchedLogical += current.name
        }
        val virtualText = if (drivePrefix != null) {
            val drive = "${drivePrefix.first().uppercaseChar()}:"
            if (matchedLogical.isEmpty()) "$drive/" else "$drive/${matchedLogical.joinToString("/")}"
        } else {
            if (matchedLogical.isEmpty()) "/" else "/${matchedLogical.joinToString("/")}"
        }
        val exists = allMatched && delegate.metadataOrNull(current) != null
        return LocatedPath(
            // The listing can mix the host's canonical drive path with slash-separated
            // child names. Resolve only matched entries, preserving virtual case rules.
            hostPath = if (exists) delegate.resolve(current) else current,
            virtualPath = Path(virtualText),
            exists = exists,
        )
    }

    private fun splitSegments(raw: String): Pair<String?, List<String>> {
        val slash = raw.replace('\\', '/')
        return if (platform == OsPlatform.Windows && slash.length >= 2 && slash[0].isLetter() && slash[1] == ':') {
            val drive = slash.substring(0, 2)
            val tail = slash.substring(2).trimStart('/').split('/').filter(String::isNotEmpty)
            drive to tail
        } else {
            null to slash.trimStart('/').split('/').filter(String::isNotEmpty)
        }
    }
}
