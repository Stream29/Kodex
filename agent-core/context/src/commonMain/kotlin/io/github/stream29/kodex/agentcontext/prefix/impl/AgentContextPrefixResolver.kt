@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.ProjectInstructionBudget
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.consumeProjectInstruction
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentcontext.skill.parseFrontmatter
import io.github.stream29.kodex.agentcontext.skill.rank
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.QualifiedCwd
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

public actual class AgentContextPrefixResolver actual constructor(
    private val contextSettings: StateFlow<AgentContextSettings>,
    private val cwdEnvironmentName: (environmentId: String) -> String,
    private val agentPathProvider: suspend (AgentId) -> List<AgentId>,
    private val remoteContextProvider: (suspend (agentId: AgentId, cwd: AgentCwd, sources: AgentContextSourceSettings) -> List<RemoteContextDocument>?)?,
    private val availableShellsProvider: (suspend (environmentId: String) -> List<String>)?,
) {
    public actual suspend fun resolve(
        settings: KodexAgentSettings,
        agentId: AgentId,
        includeWorkspaceDocs: Boolean,
        workspaceScan: (suspend (AgentContextSourceSettings) -> List<RemoteContextDocument>?)?,
    ): AgentContextPrefix {
        val cwd = settings.cwd
        val documents = when {
            !includeWorkspaceDocs -> null
            workspaceScan == null && remoteContextProvider == null -> emptyList()
            else -> try {
                val sources = contextSettings.value.sources
                if (workspaceScan != null) workspaceScan(sources)
                else checkNotNull(remoteContextProvider).invoke(agentId, cwd, sources)
            } catch (failure: kotlinx.coroutines.CancellationException) {
                throw failure
            } catch (failure: IllegalStateException) {
                throw ContextScanRejected(failure.message ?: "Workspace scan failed.", failure)
            }
        }
        val qualifiedCwd = QualifiedCwd(cwdEnvironmentName(cwd.environmentId), cwd.path)
        val sessionMeta = AgentSessionMeta(
            agentId = agentId,
            name = settings.name,
            agentPath = agentPathProvider(agentId),
        )
        if (documents == null) {
            return AgentContextPrefix(qualifiedCwd = qualifiedCwd, sessionMeta = sessionMeta)
        }
        return resolveRemotePrefix(
            qualifiedCwd = qualifiedCwd,
            documents = documents,
            sessionMeta = sessionMeta,
            availableShells = availableShellsProvider?.invoke(cwd.environmentId).orEmpty(),
        )
    }

    private fun resolveRemotePrefix(
        qualifiedCwd: QualifiedCwd,
        documents: List<RemoteContextDocument>,
        sessionMeta: AgentSessionMeta,
        availableShells: List<String>,
    ): AgentContextPrefix {
        val globalInstructions = mutableListOf<AgentsMdInstruction>()
        val projectInstructions = mutableListOf<AgentsMdInstruction>()
        var projectBudget = ProjectInstructionBudget()

        val uniqueSkills = linkedMapOf<String, AvailableSkill>()

        for (doc in documents) {
            when (doc.kind) {
                "agents_md", "agents_override_md" -> {
                    val sourcePath = Path(doc.path)
                    if (doc.scope == "user") {
                        if (doc.content.isBlank()) continue
                        globalInstructions += AgentsMdInstruction(source = sourcePath, text = doc.content)
                    } else {
                        val step = projectBudget.consumeProjectInstruction(doc.content)
                        projectBudget = step.nextBudget
                        val acceptedText = step.acceptedContent ?: continue
                        projectInstructions += AgentsMdInstruction(source = sourcePath, text = acceptedText)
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
            qualifiedCwd = qualifiedCwd,
            sessionMeta = sessionMeta,
            agentMd = globalInstructions + projectInstructions,
            availableSkills = sortedSkills,
            availableShells = availableShells,
        )
    }
}
