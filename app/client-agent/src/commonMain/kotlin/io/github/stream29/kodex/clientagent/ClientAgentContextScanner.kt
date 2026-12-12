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
import kotlinx.io.files.Path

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
    private val virtualRootDirectory: Path? = null,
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
        val entries = discoverEntries(workingDirectoryPhysical, sources)
        if (entries.size > MaxContextFiles) {
            throw IllegalStateException(
                "Context scan for '$logicalWorkdir' exceeded the $MaxContextFiles-file limit " +
                    "(discovered ${entries.size} files).",
            )
        }
        val files = ArrayList<DiscoveredContextFile>(entries.size)
        var accumulatedContentBytes = 0L
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val bytes = readContextFile(entry, "read") {
                fileSystem.readBytes(entry.physical, maxByteCount = MaxContextFileBytes + 1L)
            }
            if (bytes.size.toLong() > MaxContextFileBytes) {
                throw IllegalStateException(
                    "Context file '${entry.logicalPath}' exceeds maximum size of $MaxContextFileBytes bytes.",
                )
            }
            accumulatedContentBytes += bytes.size.toLong()
            if (accumulatedContentBytes > MaxEncodedContextResponseBytes) {
                throw IllegalStateException(
                    "Context scan response for '$logicalWorkdir' exceeds the 2 MiB limit.",
                )
            }
            files += DiscoveredContextFile(
                path = entry.logicalPath,
                scope = entry.scope,
                kind = entry.kind,
                content = readContextFile(entry, "decode UTF-8 in") { bytes.decodeToString(throwOnInvalidSequence = true) },
            )
        }
        val result = EnvironmentOperationResult.EnvironmentContextScanned(
            canonicalWorkingDirectory = logicalWorkdir,
            files = files,
            workingDirectoryStatus = if (workingDirectoryPhysical == null) {
                ContextWorkingDirectoryStatus.MissingOrNotDirectory
            } else {
                ContextWorkingDirectoryStatus.Available
            },
        )
        val encodedSize = EnvironmentControlJson.encodeToString(
            EnvironmentOperationResult.EnvironmentContextScanned.serializer(),
            result,
        ).encodeToByteArray().size.toLong()
        if (encodedSize > MaxEncodedContextResponseBytes) {
            throw IllegalStateException(
                "Encoded context scan response for '$logicalWorkdir' ($encodedSize bytes) " +
                    "exceeds the 2 MiB ($MaxEncodedContextResponseBytes-byte) cap.",
            )
        }
        return result
    }

    private suspend fun discoverEntries(
        workingDirectoryPhysical: Path?,
        sources: AgentContextSourceSettings,
    ): List<DiscoveredEntry> {
        val userRoots = resolveUserContextRoots(sources)
        val projectRoots = if (workingDirectoryPhysical == null) emptyList() else {
            resolveProjectRoots(workingDirectoryPhysical, sources)
        }

        // Deduplicate roots so project roots take precedence over global roots (matching local resolveSourcePlan).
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

        val seenPhysical = linkedSetOf<Path>()
        val results = mutableListOf<DiscoveredEntry>()

        for (root in effectiveUserRoots) {
            collectInstructionFiles(root, ScopeUser, seenPhysical, results)
        }
        for (root in effectiveProjectRoots) {
            collectInstructionFiles(root, ScopeProject, seenPhysical, results)
        }

        val discoveredSkills = mutableListOf<DiscoveredEntry>()
        for (root in effectiveUserRoots) {
            collectSkillFiles(Path(root, SkillsDirName), ScopeUser, seenPhysical, discoveredSkills)
        }
        for (root in effectiveProjectRoots) {
            collectSkillFiles(Path(root, SkillsDirName), ScopeProject, seenPhysical, discoveredSkills)
            collectSkillFiles(Path(root, ProjectAgentsSkillsPath), ScopeProject, seenPhysical, discoveredSkills)
        }
        discoveredSkills.sortWith(compareBy<DiscoveredEntry> { it.scope }.thenBy { it.logicalPath })
        results += discoveredSkills

        return results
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
            val resolved = scanPath("resolve context root '$candidate'") { fileSystem.resolve(candidate) }
            if (isWithinVirtualBoundary(resolved)) resolved else null
        }
    }

    private suspend fun resolveProjectRoots(
        workingDirectoryPhysical: Path,
        sources: AgentContextSourceSettings,
    ): List<Path> {
        val canonicalWorkdir = workingDirectoryPhysical
        val stopBoundary = virtualRootDirectory?.let { root ->
            scanPath("resolve virtual context root '$root'") { fileSystem.resolve(root) }
        }
        val roots = mutableListOf<Path>()
        if (sources.gitRootEnabled) {
            var cursor: Path? = canonicalWorkdir
            while (cursor != null) {
                val gitMarker = Path(cursor, ".git")
                if (metadata(gitMarker) != null) {
                    roots += cursor
                    break
                }
                if (stopBoundary != null && cursor == stopBoundary) break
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
        seenPhysical: MutableSet<Path>,
        output: MutableList<DiscoveredEntry>,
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
            if (!isWithinVirtualBoundary(resolved)) continue
            if (!seenPhysical.add(resolved)) continue
            output += DiscoveredEntry(
                physical = resolved,
                logicalPath = pathResolver.formatPhysicalAsLogical(resolved),
                scope = scope,
                kind = kind,
            )
            if (output.size > MaxContextFiles) return
        }
    }

    private suspend fun collectSkillFiles(
        skillsRoot: Path,
        scope: String,
        seenPhysical: MutableSet<Path>,
        output: MutableList<DiscoveredEntry>,
    ) {
        if (metadata(skillsRoot)?.isDirectory != true) return
        val canonicalSkillsRoot = scanPath("resolve skills root '$skillsRoot'") { fileSystem.resolve(skillsRoot) }
        if (!isWithinVirtualBoundary(canonicalSkillsRoot)) return

        val visitedDirs = mutableSetOf<Path>()
        var dirCount = 0

        suspend fun walk(directory: Path, depth: Int) {
            currentCoroutineContext().ensureActive()
            if (depth > MaxSkillScanDepth || dirCount >= MaxSkillDirectoriesPerRoot) return
            val resolvedDir = scanPath("resolve skill directory '$directory'") { fileSystem.resolve(directory) }
            if (!isWithinVirtualBoundary(resolvedDir)) return
            if (!visitedDirs.add(resolvedDir)) return
            dirCount += 1

            val children = scanPath("list skill directory '$resolvedDir'") {
                fileSystem.list(resolvedDir).sortedBy(Path::toString)
            }

            val skillFile = children.firstOrNull { child ->
                child.name == SkillMdFileName &&
                    metadata(child)?.isRegularFile == true
            }
            if (skillFile != null) {
                val resolvedSkill = scanPath("resolve skill file '$skillFile'") { fileSystem.resolve(skillFile) }
                if (isWithinVirtualBoundary(resolvedSkill) &&
                    seenPhysical.add(resolvedSkill)
                ) {
                    output += DiscoveredEntry(
                        physical = resolvedSkill,
                        logicalPath = pathResolver.formatPhysicalAsLogical(resolvedSkill),
                        scope = scope,
                        kind = KindSkill,
                    )
                    if (output.size > MaxContextFiles) return
                }
            }

            if (depth == MaxSkillScanDepth) return
            for (child in children) {
                if (child.name.startsWith('.')) continue
                if (metadata(child)?.isDirectory == true) {
                    walk(child, depth + 1)
                    if (output.size > MaxContextFiles) return
                }
            }
        }

        walk(canonicalSkillsRoot, depth = 0)
    }

    private suspend fun isWithinVirtualBoundary(resolvedPath: Path): Boolean {
        val virtualRoot = virtualRootDirectory ?: return true
        val canonicalRoot = scanPath("resolve virtual context root '$virtualRoot'") {
            fileSystem.resolve(virtualRoot)
        }
        return isWithinBoundary(resolvedPath, canonicalRoot)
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

    private fun isWithinBoundary(candidate: Path, boundary: Path): Boolean {
        val candStr = candidate.toString().trimEnd('/', '\\')
        val boundStr = boundary.toString().trimEnd('/', '\\')
        if (candStr == boundStr) return true
        if (!candStr.startsWith(boundStr)) return false
        val nextChar = candStr.getOrNull(boundStr.length) ?: return true
        return nextChar == '/' || nextChar == '\\'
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
