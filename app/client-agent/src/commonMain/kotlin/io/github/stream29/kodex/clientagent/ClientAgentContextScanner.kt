package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DiscoveredContextFile
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.FileFingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path

/**
 * Discovers environment-scoped user-level and project-level `AGENTS.md`, `AGENTS.override.md`,
 * and `skills/**/SKILL.md` files on this host with mtime+size -> SHA-256 fingerprint caching.
 */
internal class ClientAgentContextScanner(
    private val pathResolver: ClientAgentPathResolver,
    private val userContextRoots: List<Path>? = null,
    private val virtualRootDirectory: Path? = null,
    private val maxCacheEntries: Int = 512,
) {
    private val fileSystem: CoroutineFileSystem = pathResolver.fileSystem
    private val cacheMutex: Mutex = Mutex()
    private val fingerprintCache: LinkedHashMap<Path, CachedContentFingerprint> = LinkedHashMap()

    suspend fun evaluateContextPaths(
        workingDirectory: String,
    ): EnvironmentOperationResult.ContextPathsEvaluated {
        val resolvedWorkdir = pathResolver.resolveWorkingDirectory(workingDirectory)
        val entries = discoverEntries(resolvedWorkdir.physical)
        val instructionPaths = entries
            .filter { it.kind == KindAgentsMd || it.kind == KindAgentsOverrideMd }
            .map { it.logicalPath }
        val skillPaths = entries
            .filter { it.kind == KindSkill }
            .map { it.logicalPath }
        return EnvironmentOperationResult.ContextPathsEvaluated(
            canonicalWorkingDirectory = resolvedWorkdir.logical,
            instructionPaths = instructionPaths,
            skillPaths = skillPaths,
        )
    }

    suspend fun scanEnvironmentContext(
        workingDirectory: String,
        knownFingerprints: Map<String, String>,
    ): EnvironmentOperationResult.EnvironmentContextScanned {
        val resolvedWorkdir = pathResolver.resolveWorkingDirectory(workingDirectory)
        val entries = discoverEntries(resolvedWorkdir.physical)
        val files = entries.mapNotNull { entry ->
            currentCoroutineContext().ensureActive()
            loadContextFile(entry, knownFingerprints)
        }
        return EnvironmentOperationResult.EnvironmentContextScanned(
            canonicalWorkingDirectory = resolvedWorkdir.logical,
            files = files,
        )
    }

    private suspend fun discoverEntries(workingDirectoryPhysical: Path): List<DiscoveredEntry> {
        val userRoots = resolveUserContextRoots()
        val projectRoots = resolveProjectChain(workingDirectoryPhysical)

        val seenPhysical = linkedSetOf<Path>()
        val results = mutableListOf<DiscoveredEntry>()

        for (root in userRoots) {
            collectInstructionFiles(root, ScopeUser, seenPhysical, results)
        }
        for (root in projectRoots) {
            collectInstructionFiles(root, ScopeProject, seenPhysical, results)
        }

        val discoveredSkills = mutableListOf<DiscoveredEntry>()
        for (root in userRoots) {
            collectSkillFiles(Path(root, SkillsDirName), ScopeUser, seenPhysical, discoveredSkills)
        }
        for (root in projectRoots) {
            collectSkillFiles(Path(root, SkillsDirName), ScopeProject, seenPhysical, discoveredSkills)
            collectSkillFiles(Path(root, ProjectAgentsSkillsPath), ScopeProject, seenPhysical, discoveredSkills)
        }
        discoveredSkills.sortWith(compareBy<DiscoveredEntry> { it.scope }.thenBy { it.logicalPath })
        results += discoveredSkills

        return results
    }

    private suspend fun resolveUserContextRoots(): List<Path> {
        val explicit = userContextRoots
        if (explicit != null) {
            return explicit.mapNotNull { root ->
                if (fileSystem.metadataOrNull(root)?.isDirectory == true) {
                    runCatching { fileSystem.resolve(root) }.getOrDefault(root)
                } else {
                    null
                }
            }
        }
        val home = pathResolver.effectiveUserHomePhysical() ?: return emptyList()
        return listOf(
            Path(home, ".kodex"),
            Path(home, ".agents"),
            Path(home, ".codex"),
        ).mapNotNull { candidate ->
            if (fileSystem.metadataOrNull(candidate)?.isDirectory == true) {
                runCatching { fileSystem.resolve(candidate) }.getOrDefault(candidate)
            } else {
                null
            }
        }
    }

    private suspend fun resolveProjectChain(workingDirectoryPhysical: Path): List<Path> {
        val canonicalWorkdir = runCatching { fileSystem.resolve(workingDirectoryPhysical) }
            .getOrDefault(workingDirectoryPhysical)
        val stopBoundary = virtualRootDirectory?.let { root ->
            runCatching { fileSystem.resolve(root) }.getOrDefault(root)
        }
        val ancestorsBottomUp = mutableListOf<Path>()
        var cursor: Path? = canonicalWorkdir
        var foundGitRootIndex = -1

        while (cursor != null) {
            ancestorsBottomUp += cursor
            val gitMarker = Path(cursor, ".git")
            if (fileSystem.metadataOrNull(gitMarker) != null) {
                foundGitRootIndex = ancestorsBottomUp.lastIndex
                break
            }
            if (stopBoundary != null && cursor == stopBoundary) {
                break
            }
            val parent = cursor.parent
            if (parent == null || parent == cursor) break
            cursor = parent
        }

        return if (foundGitRootIndex >= 0) {
            ancestorsBottomUp.subList(0, foundGitRootIndex + 1).reversed()
        } else {
            listOf(canonicalWorkdir)
        }
    }

    private suspend fun collectInstructionFiles(
        root: Path,
        scope: String,
        seenPhysical: MutableSet<Path>,
        output: MutableList<DiscoveredEntry>,
    ) {
        val candidates = listOf(
            AgentsMdFileName to KindAgentsMd,
            AgentsOverrideMdFileName to KindAgentsOverrideMd,
        )
        for ((fileName, kind) in candidates) {
            val file = Path(root, fileName)
            if (fileSystem.metadataOrNull(file)?.isRegularFile != true) continue
            val resolved = runCatching { fileSystem.resolve(file) }.getOrDefault(file)
            if (!seenPhysical.add(resolved)) continue
            output += DiscoveredEntry(
                physical = resolved,
                logicalPath = pathResolver.formatPhysicalAsLogical(resolved),
                scope = scope,
                kind = kind,
            )
        }
    }

    private suspend fun collectSkillFiles(
        skillsRoot: Path,
        scope: String,
        seenPhysical: MutableSet<Path>,
        output: MutableList<DiscoveredEntry>,
    ) {
        if (fileSystem.metadataOrNull(skillsRoot)?.isDirectory != true) return
        val visitedDirs = mutableSetOf<Path>()
        var dirCount = 0

        suspend fun walk(directory: Path, depth: Int) {
            currentCoroutineContext().ensureActive()
            if (depth > MaxSkillScanDepth || dirCount >= MaxSkillDirectoriesPerRoot) return
            val resolvedDir = runCatching { fileSystem.resolve(directory) }.getOrNull() ?: return
            if (!visitedDirs.add(resolvedDir)) return
            dirCount += 1

            val children = runCatching { fileSystem.list(resolvedDir).sortedBy(Path::toString) }
                .getOrNull()
                ?: return

            val skillFile = children.firstOrNull { child ->
                child.name == SkillMdFileName && fileSystem.metadataOrNull(child)?.isRegularFile == true
            }
            if (skillFile != null) {
                val resolvedSkill = runCatching { fileSystem.resolve(skillFile) }.getOrDefault(skillFile)
                if (seenPhysical.add(resolvedSkill)) {
                    output += DiscoveredEntry(
                        physical = resolvedSkill,
                        logicalPath = pathResolver.formatPhysicalAsLogical(resolvedSkill),
                        scope = scope,
                        kind = KindSkill,
                    )
                }
            }

            if (depth == MaxSkillScanDepth) return
            for (child in children) {
                if (child.name.startsWith('.')) continue
                if (fileSystem.metadataOrNull(child)?.isDirectory == true) {
                    walk(child, depth + 1)
                }
            }
        }

        walk(skillsRoot, depth = 0)
    }

    private suspend fun loadContextFile(
        entry: DiscoveredEntry,
        knownFingerprints: Map<String, String>,
    ): DiscoveredContextFile? {
        return try {
            val osFingerprint = fileSystem.fingerprintOrNull(entry.physical) ?: return null
            val known = knownFingerprints[entry.logicalPath]
            if (known != null) {
                val cached = lookupCachedFingerprint(entry.physical, osFingerprint)
                if (cached != null && cached == known) {
                    return DiscoveredContextFile(
                        path = entry.logicalPath,
                        scope = entry.scope,
                        kind = entry.kind,
                        fingerprint = cached,
                        content = null,
                        unchanged = true,
                    )
                }
            }

            val bytes = fileSystem.readBytes(entry.physical, maxByteCount = MaxContextFileBytes)
            val contentFingerprint = "${bytes.size}:${sha256Hex(bytes)}"
            val afterFingerprint = fileSystem.fingerprintOrNull(entry.physical)
            if (afterFingerprint != null && afterFingerprint == osFingerprint) {
                storeCachedFingerprint(entry.physical, CachedContentFingerprint(afterFingerprint, contentFingerprint))
            }

            if (known != null && known == contentFingerprint) {
                DiscoveredContextFile(
                    path = entry.logicalPath,
                    scope = entry.scope,
                    kind = entry.kind,
                    fingerprint = contentFingerprint,
                    content = null,
                    unchanged = true,
                )
            } else {
                DiscoveredContextFile(
                    path = entry.logicalPath,
                    scope = entry.scope,
                    kind = entry.kind,
                    fingerprint = contentFingerprint,
                    content = bytes.decodeToString(),
                    unchanged = false,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun lookupCachedFingerprint(
        path: Path,
        osFingerprint: FileFingerprint,
    ): String? = cacheMutex.withLock {
        val cached = fingerprintCache[path] ?: return@withLock null
        if (cached.osFingerprint != osFingerprint) return@withLock null
        fingerprintCache.remove(path)
        fingerprintCache[path] = cached
        cached.contentFingerprint
    }

    private suspend fun storeCachedFingerprint(
        path: Path,
        entry: CachedContentFingerprint,
    ) {
        cacheMutex.withLock {
            fingerprintCache.remove(path)
            fingerprintCache[path] = entry
            while (fingerprintCache.size > maxCacheEntries) {
                val eldest = fingerprintCache.keys.firstOrNull() ?: break
                fingerprintCache.remove(eldest)
            }
        }
    }
}

private data class DiscoveredEntry(
    val physical: Path,
    val logicalPath: String,
    val scope: String,
    val kind: String,
)

private data class CachedContentFingerprint(
    val osFingerprint: FileFingerprint,
    val contentFingerprint: String,
)

private const val ScopeUser: String = "user"
private const val ScopeProject: String = "project"
private const val KindAgentsMd: String = "agents_md"
private const val KindAgentsOverrideMd: String = "agents_override_md"
private const val KindSkill: String = "skill"
private const val AgentsMdFileName: String = "AGENTS.md"
private const val AgentsOverrideMdFileName: String = "AGENTS.override.md"
private const val SkillMdFileName: String = "SKILL.md"
private const val SkillsDirName: String = "skills"
private const val ProjectAgentsSkillsPath: String = ".agents/skills"
private const val MaxSkillScanDepth: Int = 6
private const val MaxSkillDirectoriesPerRoot: Int = 2_000
private const val MaxContextFileBytes: Long = 256L * 1024L
