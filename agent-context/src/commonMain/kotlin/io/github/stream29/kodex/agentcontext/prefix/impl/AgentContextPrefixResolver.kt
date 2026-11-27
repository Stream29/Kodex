@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourcePlan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.filesystem.loadAgentsMd
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.skill.filesystem.FileSystemSkillsResolver
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

public actual class AgentContextPrefixResolver actual constructor(
    private val contextSettings: StateFlow<AgentContextSettings>,
) {
    private val skillsResolver = FileSystemSkillsResolver()

    public actual suspend fun resolve(settings: KodexAgentSettings, agentId: AgentId?): AgentContextPrefix {
        val context = contextSettings.value
        val cwd = settings.cwd
        val plan = resolveSourcePlan(context, cwd)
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
