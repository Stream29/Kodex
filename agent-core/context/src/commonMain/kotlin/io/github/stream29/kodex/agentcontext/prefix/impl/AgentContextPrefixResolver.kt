@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.ProjectInstructionBudget
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.consumeProjectInstruction
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentcontext.skill.parseFrontmatter
import io.github.stream29.kodex.agentcontext.skill.rank
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

public actual class AgentContextPrefixResolver actual constructor(
    private val contextSettings: StateFlow<AgentContextSettings>,
    private val remoteContextProvider: (suspend (agentId: AgentId?, cwd: AgentCwd, sources: AgentContextSourceSettings) -> RemoteContextScan?)?,
    private val agentPathProvider: (suspend (AgentId) -> List<Int>)?,
    private val availableShellsProvider: (suspend (environmentId: String) -> List<String>)?,
) {
    public actual suspend fun resolve(
        settings: KodexAgentSettings,
        agentId: AgentId?,
        includeWorkspaceDocs: Boolean,
    ): AgentContextPrefix {
        val context = contextSettings.value
        val cwd = settings.cwd
        val scan = if (!includeWorkspaceDocs || remoteContextProvider == null) {
            null
        } else {
            try {
                remoteContextProvider.invoke(agentId, cwd, context.sources)
            } catch (failure: kotlinx.coroutines.CancellationException) {
                throw failure
            } catch (failure: IllegalStateException) {
                throw ContextScanRejected(failure.message ?: "Workspace scan failed.", failure)
            } ?: throw ContextScanRejected("No daemon context available for agent $agentId.")
        }
        val agentPath = agentId?.let { agentPathProvider?.invoke(it) }.orEmpty()
        val availableShells = if (includeWorkspaceDocs && scan is RemoteContextScan.Offline) {
            emptyList()
        } else {
            availableShellsProvider?.invoke(cwd.environmentId).orEmpty()
        }
        return resolveRemotePrefix(
            cwd = cwd.path,
            sessionMeta = AgentSessionMeta(agentId = agentId, name = settings.name),
            scan = scan,
            agentPath = agentPath,
            availableShells = availableShells,
        )
    }

    private fun resolveRemotePrefix(
        cwd: String,
        sessionMeta: AgentSessionMeta,
        scan: RemoteContextScan?,
        agentPath: List<Int>,
        availableShells: List<String>,
    ): AgentContextPrefix {
        val globalInstructions = mutableListOf<AgentsMdInstruction>()
        val projectInstructions = mutableListOf<AgentsMdInstruction>()
        var projectBudget = ProjectInstructionBudget()

        val uniqueSkills = linkedMapOf<String, AvailableSkill>()

        val documents = when (scan) {
            is RemoteContextScan.Available -> scan.documents
            is RemoteContextScan.WorkingDirectoryMissing -> scan.userDocuments.filter { it.scope == "user" }
            is RemoteContextScan.Offline, null -> emptyList()
        }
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
            cwd = scan?.qualifiedCwd?.path ?: cwd,
            agentMd = AgentsMdInstructions(
                globalInstructions = globalInstructions,
                projectInstructions = projectInstructions,
            ),
            availableSkills = sortedSkills,
            sessionMeta = sessionMeta,
            offlineContext = scan as? RemoteContextScan.Offline,
            qualifiedCwd = scan?.qualifiedCwd,
            workingDirectoryMissing = scan is RemoteContextScan.WorkingDirectoryMissing,
            contextScanTruncated = scan?.truncated == true || projectBudget.truncated,
            agentPath = agentPath,
            availableShells = availableShells,
        )
    }
}
