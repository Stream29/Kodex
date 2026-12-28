package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.ProjectInstructionBudget
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.consumeProjectInstruction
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
 * a shared 32 KiB UTF-8 project instruction budget ([ProjectInstructionBudget]), an encoded
 * response cap ([MaxEncodedContextResponseBytes] = 2 MiB), and localized error isolation for
 * optional skills and custom context roots.
 */
internal class ClientAgentContextScanner(
    private val pathResolver: ClientAgentPathResolver,
    private val userContextRoots: List<Path>? = null,
) {
    private val fileSystem: CoroutineFileSystem = pathResolver.fileSystem

    suspend fun scanEnvironmentContext(
        workingDirectory: String?,
        sources: AgentContextSourceSettings = AgentContextSourceSettings(),
    ): EnvironmentOperationResult.EnvironmentContextScanned {
        val workingDirectoryPhysical: Path?
        val logicalWorkdir: String?
        val workingDirectoryStatus: ContextWorkingDirectoryStatus?
        if (workingDirectory == null) {
            workingDirectoryPhysical = null
            logicalWorkdir = null
            workingDirectoryStatus = null
        } else {
            val resolved = try {
                val resolvedWorkdir = pathResolver.resolveWorkingDirectory(workingDirectory)
                resolvedWorkdir.physical to resolvedWorkdir.logical
            } catch (missing: MissingWorkingDirectoryException) {
                null to missing.logicalPath
            }
            workingDirectoryPhysical = resolved.first
            logicalWorkdir = resolved.second
            workingDirectoryStatus = if (workingDirectoryPhysical == null) {
                ContextWorkingDirectoryStatus.MissingOrNotDirectory
            } else {
                ContextWorkingDirectoryStatus.Available
            }
        }
        val discovery = discoverEntries(
            workingDirectoryPhysical = workingDirectoryPhysical,
            sources = sources,
            includeBuiltInUserRoots = workingDirectory != null,
        )
        val files = ArrayList<DiscoveredContextFile>(discovery.entries.size)
        val result = EnvironmentOperationResult.EnvironmentContextScanned(
            canonicalWorkingDirectory = logicalWorkdir,
            files = files,
            workingDirectoryStatus = workingDirectoryStatus,
        )
        // The compact JSON array adds only commas to the encoded files. Reserve the envelope
        // with truncated=false (one byte longer than true), including the result discriminator.
        var remaining = MaxEncodedContextResponseBytes - EnvironmentControlJson.encodeToString(
            EnvironmentOperationResult.serializer(), result,
        ).encodeToByteArray().size
        var truncated = discovery.truncated
        var projectBudget = ProjectInstructionBudget()
        for (entry in discovery.entries) {
            currentCoroutineContext().ensureActive()
            if (remaining <= 0) {
                truncated = true
                break
            }
            val isProjectInstruction = entry.scope == ScopeProject &&
                (entry.kind == KindAgentsMd || entry.kind == KindAgentsOverrideMd)
            if (isProjectInstruction && projectBudget.truncated) {
                truncated = true
                continue
            }
            val readLimit = if (isProjectInstruction) MaxContextFileBytes else minOf(MaxContextFileBytes, remaining)
            val isOptional = entry.kind == KindSkill || entry.customRootIndex != null
            val decoded = if (isOptional) {
                val action = if (entry.kind == KindSkill) {
                    "read or decode skill file"
                } else {
                    "read or decode custom instruction file"
                }
                try {
                    val bytes = readBoundedBytes(entry.physical, readLimit)
                    if (bytes == null) {
                        truncated = true
                        continue
                    }
                    bytes.decodeToString(throwOnInvalidSequence = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    truncated = true
                    logOptionalScanFailure(
                        action = action,
                        path = entry.logicalPath,
                        scope = entry.scope,
                        kind = entry.kind,
                        customRootIndex = entry.customRootIndex,
                        failure = failure,
                    )
                    continue
                }
            } else {
                val bytes = readContextFile(entry, "read") {
                    readBoundedBytes(entry.physical, readLimit)
                }
                if (bytes == null) {
                    truncated = true
                    continue
                }
                readContextFile(entry, "decode UTF-8 in") {
                    bytes.decodeToString(throwOnInvalidSequence = true)
                }
            }
            if (isProjectInstruction) {
                val step = projectBudget.consumeProjectInstruction(decoded)
                val accepted = step.acceptedContent
                if (accepted == null) {
                    projectBudget = step.nextBudget
                    if (step.dropped) truncated = true
                    continue
                }
                val file = DiscoveredContextFile(
                    path = entry.logicalPath,
                    scope = entry.scope,
                    kind = entry.kind,
                    content = accepted,
                    customRootIndex = entry.customRootIndex,
                )
                val size = encodedEntrySize(file, files.isEmpty())
                if (size > remaining) {
                    truncated = true
                    continue
                }
                remaining -= size
                files += file
                projectBudget = step.nextBudget
                if (step.dropped) truncated = true
            } else {
                val file = DiscoveredContextFile(
                    path = entry.logicalPath,
                    scope = entry.scope,
                    kind = entry.kind,
                    content = decoded,
                    customRootIndex = entry.customRootIndex,
                )
                val size = encodedEntrySize(file, files.isEmpty())
                if (size > remaining) {
                    truncated = true
                    continue
                }
                remaining -= size
                files += file
            }
        }
        return result.copy(truncated = truncated)
    }

    private suspend fun readBoundedBytes(path: Path, limit: Long): ByteArray? =
        fileSystem.useSource(path) { source ->
            val buffer = Buffer()
            while (buffer.size <= limit) {
                currentCoroutineContext().ensureActive()
                if (source.readAtMostTo(buffer, limit + 1L - buffer.size) == -1L) break
            }
            if (buffer.size > limit) null else buffer.readByteArray()
        }

    private fun encodedEntrySize(file: DiscoveredContextFile, first: Boolean): Int =
        EnvironmentControlJson.encodeToString(DiscoveredContextFile.serializer(), file)
            .encodeToByteArray().size + if (first) 0 else 1

    private suspend fun discoverEntries(
        workingDirectoryPhysical: Path?,
        sources: AgentContextSourceSettings,
        includeBuiltInUserRoots: Boolean,
    ): Discovery {
        val discovery = Discovery()
        val userRoots = resolveUserContextRoots(
            sources = sources,
            discovery = discovery,
            includeBuiltInRoots = includeBuiltInUserRoots,
        )
        val projectRoots = if (workingDirectoryPhysical == null) emptyList() else {
            resolveProjectRoots(workingDirectoryPhysical, sources)
        }

        // Project roots take precedence over global roots. Among user roots, built-in precedes
        // custom and the first occurrence wins physical alias deduplication.
        val selected = linkedMapOf<Path, RootSource>()
        for (root in userRoots) {
            if (root.physical !in selected) {
                selected[root.physical] = RootSource(scope = ScopeUser, customRootIndex = root.customRootIndex)
            }
        }
        for (root in projectRoots) {
            selected.remove(root)
            selected[root] = RootSource(scope = ScopeProject, customRootIndex = null)
        }
        val effectiveUserRoots = selected.entries.filter { it.value.scope == ScopeUser }
        val effectiveProjectRoots = selected.entries.filter { it.value.scope == ScopeProject }

        for ((root, source) in selected) {
            collectInstructionFiles(root, source.scope, source.customRootIndex, discovery)
            if (discovery.fileLimitExceeded) return discovery
        }
        val skillStart = discovery.entries.size
        for ((root, source) in effectiveUserRoots) {
            collectSkillFiles(Path(root, SkillsDirName), source.scope, source.customRootIndex, discovery)
            if (discovery.fileLimitExceeded) break
        }
        for ((root, _) in effectiveProjectRoots) {
            if (discovery.fileLimitExceeded) break
            collectSkillFiles(Path(root, SkillsDirName), ScopeProject, null, discovery)
            if (discovery.fileLimitExceeded) break
            collectSkillFiles(Path(root, ProjectAgentsSkillsPath), ScopeProject, null, discovery)
        }
        // Match mergeContextDocuments: preserve discovery order within built-in user and project
        // skill groups; sort only custom user skills by root index and logical path.
        discovery.entries.subList(skillStart, discovery.entries.size).sortWith(
            compareBy<DiscoveredEntry> { it.skillGroupOrder() }
                .thenBy { if (it.skillGroupOrder() == SkillGroupCustomUser) it.customRootIndex ?: -1 else 0 }
                .thenBy { if (it.skillGroupOrder() == SkillGroupCustomUser) it.logicalPath else "" },
        )
        return discovery
    }

    private suspend fun resolveUserContextRoots(
        sources: AgentContextSourceSettings,
        discovery: Discovery,
        includeBuiltInRoots: Boolean,
    ): List<ResolvedContextRoot> {
        val resolved = mutableListOf<ResolvedContextRoot>()
        if (includeBuiltInRoots) {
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
            for (candidate in baseRoots) {
                if (metadata(candidate)?.isDirectory != true) {
                    if (explicit != null) {
                        ContextScanLogger.warn { "Context root '$candidate' does not exist or is not a directory" }
                    }
                    continue
                }
                val canonical = scanPath("resolve context root '$candidate'") { fileSystem.resolve(candidate) }
                resolved += ResolvedContextRoot(canonical, customRootIndex = null)
            }
        }
        for ((index, custom) in sources.customSources.withIndex()) {
            if (!custom.enabled) continue
            val raw = custom.path
            if (raw.isEmpty() || raw.startsWith("$")) continue
            val canonical = isolateOptionalScan(
                action = "resolve custom context root",
                path = raw,
                discovery = discovery,
                scope = ScopeUser,
                customRootIndex = index,
            ) {
                val candidate = pathResolver.resolvePath(raw).physical
                if (pathResolver.contextMetadataOrNull(candidate)?.isDirectory != true) {
                    ContextScanLogger.warn { "Context root '$candidate' does not exist or is not a directory" }
                    null
                } else {
                    fileSystem.resolve(candidate)
                }
            }
            if (canonical != null) resolved += ResolvedContextRoot(canonical, customRootIndex = index)
        }
        return resolved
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
        customRootIndex: Int?,
        discovery: Discovery,
    ) {
        val candidates = listOf(
            AgentsMdFileName to KindAgentsMd,
            AgentsOverrideMdFileName to KindAgentsOverrideMd,
        )
        for ((fileName, kind) in candidates) {
            val file = Path(root, fileName)
            val metadata = if (customRootIndex != null) {
                isolateOptionalScan(
                    action = "inspect instruction file",
                    path = file.toString(),
                    discovery = discovery,
                    scope = scope,
                    kind = kind,
                    customRootIndex = customRootIndex,
                ) {
                    pathResolver.contextMetadataOrNull(file)
                }
            } else {
                metadata(file)
            }
            if (metadata?.isRegularFile != true) continue
            val resolved = if (customRootIndex != null) {
                isolateOptionalScan(
                    action = "resolve instruction file",
                    path = file.toString(),
                    discovery = discovery,
                    scope = scope,
                    kind = kind,
                    customRootIndex = customRootIndex,
                ) {
                    fileSystem.resolve(file)
                } ?: continue
            } else {
                scanPath("resolve instruction file '$file'") { fileSystem.resolve(file) }
            }
            if (discovery.contains(resolved)) continue
            val logicalPath = if (customRootIndex != null) {
                isolateOptionalScan(
                    action = "format instruction path",
                    path = resolved.toString(),
                    discovery = discovery,
                    scope = scope,
                    kind = kind,
                    customRootIndex = customRootIndex,
                ) {
                    pathResolver.formatPhysicalAsLogical(resolved)
                } ?: continue
            } else {
                scanPath("format instruction path '$resolved'") {
                    pathResolver.formatPhysicalAsLogical(resolved)
                }
            }
            discovery.add(resolved, logicalPath, scope, kind, customRootIndex)
            if (discovery.fileLimitExceeded) return
        }
    }

    private suspend fun collectSkillFiles(
        skillsRoot: Path,
        scope: String,
        customRootIndex: Int?,
        discovery: Discovery,
    ) {
        val rootMetadata = isolateOptionalScan(
            action = "inspect skills root",
            path = skillsRoot.toString(),
            discovery = discovery,
            scope = scope,
            kind = KindSkill,
            customRootIndex = customRootIndex,
        ) {
            pathResolver.contextMetadataOrNull(skillsRoot)
        }
        if (rootMetadata?.isDirectory != true) return
        val canonicalSkillsRoot = isolateOptionalScan(
            action = "resolve skills root",
            path = skillsRoot.toString(),
            discovery = discovery,
            scope = scope,
            kind = KindSkill,
            customRootIndex = customRootIndex,
        ) {
            fileSystem.resolve(skillsRoot)
        } ?: return

        val visitedDirs = mutableSetOf<Path>()
        suspend fun walk(directory: Path, depth: Int) {
            currentCoroutineContext().ensureActive()
            val resolvedDir = isolateOptionalScan(
                action = "resolve skill directory",
                path = directory.toString(),
                discovery = discovery,
                scope = scope,
                kind = KindSkill,
                customRootIndex = customRootIndex,
            ) {
                fileSystem.resolve(directory)
            } ?: return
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

            val children = isolateOptionalScan(
                action = "list skill directory",
                path = resolvedDir.toString(),
                discovery = discovery,
                scope = scope,
                kind = KindSkill,
                customRootIndex = customRootIndex,
            ) {
                fileSystem.list(resolvedDir).sortedBy(Path::toString)
            } ?: return

            val skillCandidate = children.firstOrNull { it.name == SkillMdFileName }
            if (skillCandidate != null) {
                val discoveredSkill = isolateOptionalScan(
                    action = "inspect skill file",
                    path = skillCandidate.toString(),
                    discovery = discovery,
                    scope = scope,
                    kind = KindSkill,
                    customRootIndex = customRootIndex,
                ) {
                    val resolvedSkill = fileSystem.resolve(skillCandidate)
                    if (pathResolver.contextMetadataOrNull(resolvedSkill)?.isRegularFile != true) {
                        null
                    } else if (discovery.contains(resolvedSkill)) {
                        null
                    } else {
                        resolvedSkill to pathResolver.formatPhysicalAsLogical(resolvedSkill)
                    }
                }
                if (discoveredSkill != null) {
                    discovery.add(discoveredSkill.first, discoveredSkill.second, scope, KindSkill, customRootIndex)
                    if (discovery.fileLimitExceeded) return
                }
            }

            for (child in children) {
                if (child.name.startsWith('.')) continue
                val childMetadata = isolateOptionalScan(
                    action = "inspect skill entry",
                    path = child.toString(),
                    discovery = discovery,
                    scope = scope,
                    kind = KindSkill,
                    customRootIndex = customRootIndex,
                ) {
                    pathResolver.contextMetadataOrNull(child)
                }
                if (childMetadata?.isDirectory == true) {
                    walk(child, depth + 1)
                    if (discovery.fileLimitExceeded || visitedDirs.size > MaxSkillDirectoriesPerRoot) return
                }
            }
        }

        walk(canonicalSkillsRoot, depth = 0)
    }

    private class Discovery {
        val entries = mutableListOf<DiscoveredEntry>()
        private val seen = mutableSetOf<Path>()
        val fileLimitExceeded: Boolean get() = seen.size > MaxContextFiles
        var truncated = false

        fun contains(path: Path): Boolean = path in seen

        fun add(path: Path, logicalPath: String, scope: String, kind: String, customRootIndex: Int?) {
            if (!seen.add(path)) return
            if (fileLimitExceeded) truncated = true
            else entries += DiscoveredEntry(path, logicalPath, scope, kind, customRootIndex)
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

    private inline fun <T> isolateOptionalScan(
        action: String,
        path: String,
        discovery: Discovery,
        scope: String? = null,
        kind: String? = null,
        customRootIndex: Int? = null,
        block: () -> T,
    ): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        discovery.truncated = true
        logOptionalScanFailure(
            action = action,
            path = path,
            scope = scope,
            kind = kind,
            customRootIndex = customRootIndex,
            failure = failure,
        )
        null
    }

    private fun logOptionalScanFailure(
        action: String,
        path: String,
        failure: Exception,
        scope: String? = null,
        kind: String? = null,
        customRootIndex: Int? = null,
    ) {
        val detail = buildString {
            append("Skipping optional context scan item (action=")
            append(action)
            append(", path='")
            append(path.replace("\u0000", "\\u0000"))
            append('\'')
            if (scope != null) {
                append(", scope=")
                append(scope)
            }
            if (kind != null) {
                append(", kind=")
                append(kind)
            }
            if (customRootIndex != null) {
                append(", customRootIndex=")
                append(customRootIndex)
            }
            append(", error=")
            append(failure::class.simpleName ?: "Exception")
            val summary = failure.message?.lineSequence()?.firstOrNull()?.take(200)
            if (!summary.isNullOrBlank()) {
                append(": ")
                append(summary)
            }
            append(')')
        }
        ContextScanLogger.warn { detail }
    }

    private inline fun <T> readContextFile(entry: DiscoveredEntry, action: String, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw IllegalStateException("Could not $action context file '${entry.logicalPath}' (${entry.scope}, ${entry.kind})", failure)
    }
}

private data class ResolvedContextRoot(
    val physical: Path,
    val customRootIndex: Int?,
)

private data class RootSource(
    val scope: String,
    val customRootIndex: Int?,
)

private data class DiscoveredEntry(
    val physical: Path,
    val logicalPath: String,
    val scope: String,
    val kind: String,
    val customRootIndex: Int?,
)

private fun DiscoveredEntry.skillGroupOrder(): Int = when {
    scope == ScopeProject -> SkillGroupProject
    customRootIndex == null -> SkillGroupBuiltInUser
    else -> SkillGroupCustomUser
}

private const val SkillGroupBuiltInUser: Int = 0
private const val SkillGroupCustomUser: Int = 1
private const val SkillGroupProject: Int = 2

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
