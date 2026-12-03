@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourcePlan
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.filesystem.loadAgentsMd
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentcontext.skill.filesystem.FileSystemSkillsResolver
import io.github.stream29.kodex.agentcontext.skill.filesystem.parseFrontmatter
import io.github.stream29.kodex.agentcontext.skill.filesystem.rank
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

private const val RemoteProjectDocMaxBytes: Int = 32 * 1024

public actual class AgentContextPrefixResolver actual constructor(
    private val contextSettings: StateFlow<AgentContextSettings>,
    private val remoteContextProvider: (suspend (agentId: AgentId?, cwd: String, sources: AgentContextSourceSettings) -> List<RemoteContextDocument>?)?,
) {
    private val skillsResolver = FileSystemSkillsResolver()

    public actual suspend fun resolve(settings: KodexAgentSettings, agentId: AgentId?): AgentContextPrefix {
        val context = contextSettings.value
        val cwd = settings.cwd
        val remoteDocuments = remoteContextProvider?.invoke(agentId, cwd, context.sources)
        if (remoteDocuments != null) {
            return resolveRemotePrefix(
                context = context,
                settings = settings,
                agentId = agentId,
                documents = remoteDocuments,
            )
        }
        val plan = resolveSourcePlan(context, Path(cwd))
        val agentsMd = loadAgentsMd(plan)
        val skills = skillsResolver.resolve(plan)
        return AgentContextPrefix(
            cwd = cwd,
            shell = context.shell,
            agentMd = agentsMd.instructions,
            availableSkills = skills.skills,
            sessionMeta = AgentSessionMeta(agentId = agentId, name = settings.name),
            requestUserInputMode = settings.requestUserInputMode,
        )
    }

    private fun resolveRemotePrefix(
        context: AgentContextSettings,
        settings: KodexAgentSettings,
        agentId: AgentId?,
        documents: List<RemoteContextDocument>,
    ): AgentContextPrefix {
        val globalInstructions = mutableListOf<AgentsMdInstruction>()
        val projectInstructions = mutableListOf<AgentsMdInstruction>()
        var remainingProjectBytes = RemoteProjectDocMaxBytes

        val uniqueSkills = linkedMapOf<String, AvailableSkill>()

        for (doc in documents) {
            when (doc.kind) {
                "agents_md", "agents_override_md" -> {
                    if (doc.content.isBlank()) continue
                    val sourcePath = Path(doc.path)
                    if (doc.scope == "user") {
                        globalInstructions += AgentsMdInstruction(source = sourcePath, text = doc.content)
                    } else {
                        if (remainingProjectBytes <= 0) continue
                        val rawBytes = doc.content.encodeToByteArray()
                        val acceptedText = if (rawBytes.size <= remainingProjectBytes) {
                            remainingProjectBytes -= rawBytes.size
                            doc.content
                        } else {
                            var end = remainingProjectBytes
                            while (end in 1 until rawBytes.size && (rawBytes[end].toInt() and 0b1100_0000) == 0b1000_0000) {
                                end -= 1
                            }
                            remainingProjectBytes = 0
                            rawBytes.decodeToString(endIndex = end)
                        }
                        if (acceptedText.isNotBlank()) {
                            projectInstructions += AgentsMdInstruction(source = sourcePath, text = acceptedText)
                        }
                    }
                }
                "skill" -> {
                    val skillPath = Path(doc.path)
                    val frontmatter = parseFrontmatter(doc.content, skillPath) ?: continue
                    val scope = if (doc.scope == "user") SkillScope.User else SkillScope.Repo
                    val skillRoot = skillPath.parent?.parent ?: skillPath.parent ?: skillPath
                    val skill = AvailableSkill(
                        name = frontmatter.name,
                        description = frontmatter.description,
                        path = skillPath,
                        source = SkillSource(
                            authorityId = "remote",
                            scope = scope,
                            root = skillRoot,
                        ),
                    )
                    val existing = uniqueSkills[skill.name]
                    if (existing == null || skill.source.scope == SkillScope.Repo || existing.source.scope == SkillScope.User) {
                        uniqueSkills[skill.name] = skill
                    }
                }
            }
        }

        val sortedSkills = uniqueSkills.values.sortedWith(
            compareBy<AvailableSkill> { it.source.scope.rank }
                .thenBy { it.name }
                .thenBy { it.path.toString() },
        )
        return AgentContextPrefix(
            cwd = settings.cwd,
            shell = context.shell,
            agentMd = AgentsMdInstructions(
                globalInstructions = globalInstructions,
                projectInstructions = projectInstructions,
            ),
            availableSkills = sortedSkills,
            sessionMeta = AgentSessionMeta(agentId = agentId, name = settings.name),
            requestUserInputMode = settings.requestUserInputMode,
        )
    }
}

internal suspend fun resolveSourcePlan(
    context: AgentContextSettings,
    cwd: Path,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
): AgentContextSourcePlan {
    val normalizedCwd = if (cwd.toString().isEmpty()) Path(".") else cwd
    val resolvedCwd = fileSystem.resolveAllowingMissing(normalizedCwd)
    val global = buildList {
        if (context.sources.agentsHomeEnabled) add(context.agentsHome)
        if (context.sources.kodexHomeEnabled) add(context.kodexHome)
        if (context.sources.codexHomeEnabled) add(context.codexHome)
        context.sources.customSources
            .filter(AgentContextCustomSource::enabled)
            .mapNotNull { source -> source.path.toContextPath() }
            .forEach { path -> add(path) }
    }.map { path -> fileSystem.resolveAllowingMissing(path) }
    val project = buildList {
        if (context.sources.gitRootEnabled) {
            nearestProjectRoot(resolvedCwd, fileSystem)?.let(::add)
        }
        if (context.sources.workingDirectoryEnabled) add(resolvedCwd)
    }
    val selected = linkedMapOf<Path, Boolean>()
    global.forEach { path -> selected.putIfAbsent(path, false) }
    project.forEach { path ->
        selected.remove(path)
        selected[path] = true
    }
    return AgentContextSourcePlan(
        globalRoots = selected.filterValues { isProject -> !isProject }.keys.toList(),
        projectRoots = selected.filterValues { isProject -> isProject }.keys.toList(),
    )
}

private suspend fun nearestProjectRoot(
    cwd: Path,
    fileSystem: CoroutineFileSystem,
): Path? {
    var cursor: Path? = cwd
    while (cursor != null) {
        if (fileSystem.metadataOrNull(Path(cursor, ".git")) != null) return cursor
        cursor = cursor.parent
    }
    return null
}

private fun String.toContextPath(): Path? {
    if (isBlank() || startsWith("$")) return null
    val home = Path(requireUserHomeDirectory())
    return when {
        this == "~" -> home
        startsWith("~/") -> Path(home, substring(2))
        else -> Path(this).takeIf(Path::isAbsolute)
    }
}

private suspend fun CoroutineFileSystem.resolveAllowingMissing(path: Path): Path {
    if (metadataOrNull(path) != null) return resolve(path)
    val parent = path.parent
    val resolvedParent = if (parent == null) resolve(Path(".")) else resolveAllowingMissing(parent)
    return Path(resolvedParent, path.name)
}

private fun <K, V> MutableMap<K, V>.putIfAbsent(key: K, value: V) {
    if (key !in this) this[key] = value
}
