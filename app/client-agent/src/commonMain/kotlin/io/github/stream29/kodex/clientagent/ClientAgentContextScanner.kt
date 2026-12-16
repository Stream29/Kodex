package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.env.protocol.ContextWorkingDirectoryStatus
import io.github.stream29.kodex.env.protocol.DiscoveredContextFile
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.readByteArray

/**
 * Discovers environment-scoped user-level and project-level `AGENTS.md`, `AGENTS.override.md`,
 * and `skills/**/SKILL.md` files on this host in a single bounded scan per request.
 *
 * Aligns with local context resolution by honoring [AgentContextSourceSettings], trusting
 * host symlinks while preserving cycle protection, a file-count cap ([MaxContextFiles]),
 * and an encoded response cap ([MaxEncodedContextResponseBytes] = 2 MiB).
 */
internal class ClientAgentContextScanner(
    private val pathResolver: ClientAgentPathResolver,
    private val userContextRoots: List<Path>? = null,
) {
    private val fileSystem: CoroutineFileSystem = pathResolver.fileSystem

    suspend fun scanEnvironmentContext(
        workingDirectory: String,
        sources: AgentContextSourceSettings = AgentContextSourceSettings(),
    ): EnvironmentOperationResult.EnvironmentContextScanned {
        val (workingDirectoryPhysical, logicalWorkdir) = try {
            val resolvedWorkdir = pathResolver.resolveWorkingDirectory(workingDirectory)
            resolvedWorkdir.physical to resolvedWorkdir.logical
        } catch (missing: MissingWorkingDirectoryException) {
            null to missing.logicalPath
        }
        val discovery = discoverEntries(workingDirectoryPhysical, sources)
        val files = ArrayList<DiscoveredContextFile>(discovery.entries.size)
        val result = EnvironmentOperationResult.EnvironmentContextScanned(
            canonicalWorkingDirectory = logicalWorkdir,
            files = files,
            workingDirectoryStatus = if (workingDirectoryPhysical == null) {
                ContextWorkingDirectoryStatus.MissingOrNotDirectory
            } else {
                ContextWorkingDirectoryStatus.Available
            },
        )
        // The compact JSON array adds only commas to the encoded files. Reserve the envelope
        // with truncated=false (one byte longer than true), including the result discriminator.
        var remaining = MaxEncodedContextResponseBytes - EnvironmentControlJson.encodeToString(
            EnvironmentOperationResult.serializer(), result,
        ).encodeToByteArray().size
        var truncated = discovery.truncated
        for (entry in discovery.entries) {
            currentCoroutineContext().ensureActive()
            val limit = minOf(MaxContextFileBytes, remaining)
            if (limit <= 0) {
                truncated = true
                break
            }
            val bytes = readContextFile(entry, "read") {
                fileSystem.useSource(entry.physical) { source ->
                    val buffer = Buffer()
                    while (buffer.size <= limit) {
                        currentCoroutineContext().ensureActive()
                        if (source.readAtMostTo(buffer, limit + 1L - buffer.size) == -1L) break
                    }
                    if (buffer.size > limit) null else buffer.readByteArray()
                }
            }
            if (bytes == null) {
                truncated = true
                continue
            }
            val file = DiscoveredContextFile(
                path = entry.logicalPath,
                scope = entry.scope,
                kind = entry.kind,
                content = readContextFile(entry, "decode UTF-8 in") { bytes.decodeToString(throwOnInvalidSequence = true) },
            )
            val size = EnvironmentControlJson.encodeToString(DiscoveredContextFile.serializer(), file)
                .encodeToByteArray().size + if (files.isEmpty()) 0 else 1
            if (size > remaining) {
                truncated = true
                continue
            }
            remaining -= size
            files += file
        }
        return result.copy(truncated = truncated)
    }

    private suspend fun discoverEntries(
        workingDirectoryPhysical: Path?,
        sources: AgentContextSourceSettings,
    ): Discovery {
        val userRoots = resolveUserContextRoots(sources)
        val projectRoots = if (workingDirectoryPhysical == null) emptyList() else {
            resolveProjectRoots(workingDirectoryPhysical, sources)
        }

        // Project roots take precedence over global roots.
        val selected = linkedMapOf<Path, Boolean>()
        for (root in userRoots) {
            if (root !in selected) selected[root] = false
        }
        for (root in projectRoots) {
            selected.remove(root)
            selected[root] = true
        }
        val effectiveUserRoots = selected.filterValues { !it }.keys.toList()
        val effectiveProjectRoots = selected.filterValues { it }.keys.toList()

        val discovery = Discovery()
        for ((root, project) in selected) {
            collectInstructionFiles(root, if (project) ScopeProject else ScopeUser, discovery)
            if (discovery.fileLimitExceeded) return discovery
        }
        val skillStart = discovery.entries.size
        for (root in effectiveUserRoots) {
            collectSkillFiles(Path(root, SkillsDirName), ScopeUser, discovery)
            if (discovery.fileLimitExceeded) break
        }
        for (root in effectiveProjectRoots) {
            if (discovery.fileLimitExceeded) break
            collectSkillFiles(Path(root, SkillsDirName), ScopeProject, discovery)
            if (discovery.fileLimitExceeded) break
            collectSkillFiles(Path(root, ProjectAgentsSkillsPath), ScopeProject, discovery)
        }
        discovery.entries.subList(skillStart, discovery.entries.size)
            .sortWith(compareBy<DiscoveredEntry> { it.scope }.thenBy { it.logicalPath })
        return discovery
    }

    private suspend fun resolveUserContextRoots(sources: AgentContextSourceSettings): List<Path> {
        val explicit = userContextRoots
        val baseRoots = if (explicit != null) {
            explicit
        } else {
            val home = pathResolver.effectiveUserHomePhysical()
            if (home != null) {
                buildList {
                    if (sources.agentsHomeEnabled) add(Path(home, ".agents"))
                    if (sources.kodexHomeEnabled) add(Path(home, ".kodex"))
                    if (sources.codexHomeEnabled) add(Path(home, ".codex"))
                }
            } else {
                emptyList()
            }
        }
        val customRoots = sources.customSources
            .filter(AgentContextCustomSource::enabled)
            .mapNotNull { custom ->
                val raw = custom.path.trim()
                if (raw.isEmpty() || raw.startsWith("$")) {
                    null
                } else {
                    scanPath("resolve configured context root '$raw'") { pathResolver.resolvePath(raw).physical }
                }
            }
        return (baseRoots + customRoots).mapNotNull { candidate ->
            if (metadata(candidate)?.isDirectory != true) {
                if (candidate in customRoots || explicit != null) {
                    ContextScanLogger.warn { "Context root '$candidate' does not exist or is not a directory" }
                }
                return@mapNotNull null
            }
            scanPath("resolve context root '$candidate'") { fileSystem.resolve(candidate) }
        }
    }

    private suspend fun resolveProjectRoots(
        workingDirectoryPhysical: Path,
        sources: AgentContextSourceSettings,
    ): List<Path> {
        val canonicalWorkdir = workingDirectoryPhysical
        val roots = mutableListOf<Path>()
        if (sources.gitRootEnabled) {
            var cursor: Path? = canonicalWorkdir
            while (cursor != null) {
                val gitMarker = Path(cursor, ".git")
                if (metadata(gitMarker) != null) {
                    roots += cursor
                    break
                }
                val parent = cursor.parent
                if (parent == null || parent == cursor) break
                cursor = parent
            }
        }
        if (sources.workingDirectoryEnabled) {
            roots += canonicalWorkdir
        }
        return roots
    }

    private suspend fun collectInstructionFiles(
        root: Path,
        scope: String,
        discovery: Discovery,
    ) {
        val candidates = listOf(
            AgentsMdFileName to KindAgentsMd,
            AgentsOverrideMdFileName to KindAgentsOverrideMd,
        )
        for ((fileName, kind) in candidates) {
            val file = Path(root, fileName)
            val metadata = metadata(file)
            if (metadata?.isRegularFile != true) continue
            val resolved = scanPath("resolve instruction file '$file'") { fileSystem.resolve(file) }
            discovery.add(resolved, scope, kind)
            if (discovery.fileLimitExceeded) return
        }
    }

    private suspend fun collectSkillFiles(
        skillsRoot: Path,
        scope: String,
        discovery: Discovery,
    ) {
        if (metadata(skillsRoot)?.isDirectory != true) return
        val canonicalSkillsRoot = scanPath("resolve skills root '$skillsRoot'") { fileSystem.resolve(skillsRoot) }

        val visitedDirs = mutableSetOf<Path>()
        suspend fun walk(directory: Path, depth: Int) {
            currentCoroutineContext().ensureActive()
            val resolvedDir = scanPath("resolve skill directory '$directory'") { fileSystem.resolve(directory) }
            if (resolvedDir in visitedDirs) return
            if (depth > MaxSkillScanDepth) {
                discovery.truncated = true
                return
            }
            visitedDirs += resolvedDir
            if (visitedDirs.size > MaxSkillDirectoriesPerRoot) {
                discovery.truncated = true
                return
            }

            val children = scanPath("list skill directory '$resolvedDir'") {
                fileSystem.list(resolvedDir).sortedBy(Path::toString)
            }

            val skillFile = children.firstOrNull { child ->
                child.name == SkillMdFileName &&
                    metadata(child)?.isRegularFile == true
            }
            if (skillFile != null) {
                val resolvedSkill = scanPath("resolve skill file '$skillFile'") { fileSystem.resolve(skillFile) }
                discovery.add(resolvedSkill, scope, KindSkill)
                if (discovery.fileLimitExceeded) return
            }

            for (child in children) {
                if (child.name.startsWith('.')) continue
                if (metadata(child)?.isDirectory == true) {
                    walk(child, depth + 1)
                    if (discovery.fileLimitExceeded || visitedDirs.size > MaxSkillDirectoriesPerRoot) return
                }
            }
        }

        walk(canonicalSkillsRoot, depth = 0)
    }

    private inner class Discovery {
        val entries = mutableListOf<DiscoveredEntry>()
        private val seen = mutableSetOf<Path>()
        val fileLimitExceeded: Boolean get() = seen.size > MaxContextFiles
        var truncated = false

        suspend fun add(path: Path, scope: String, kind: String) {
            if (!seen.add(path)) return
            if (fileLimitExceeded) truncated = true
            else entries += DiscoveredEntry(path, pathResolver.formatPhysicalAsLogical(path), scope, kind)
        }
    }

    private suspend fun metadata(path: Path) =
        scanPath("inspect '$path'") { pathResolver.contextMetadataOrNull(path) }

    private inline fun <T> scanPath(action: String, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw IllegalStateException("Could not $action while scanning environment context", failure)
    }

    private inline fun <T> readContextFile(entry: DiscoveredEntry, action: String, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw IllegalStateException("Could not $action context file '${entry.logicalPath}' (${entry.scope}, ${entry.kind})", failure)
    }
}

private data class DiscoveredEntry(
    val physical: Path,
    val logicalPath: String,
    val scope: String,
    val kind: String,
)

private val ContextScanLogger = KotlinLogging.logger {}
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
private const val MaxContextFiles: Int = 256
private const val MaxContextFileBytes: Long = 256L * 1024L
private const val MaxEncodedContextResponseBytes: Long = 2L * 1024L * 1024L
