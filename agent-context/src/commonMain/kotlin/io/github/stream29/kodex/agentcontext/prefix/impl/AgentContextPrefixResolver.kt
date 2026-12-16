@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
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
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

private const val RemoteProjectDocMaxBytes: Int = 32 * 1024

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
            checkNotNull(
                remoteContextProvider.invoke(agentId, cwd, context.sources),
            ) { "No daemon context available for agent $agentId." }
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
            requestUserInputMode = settings.requestUserInputMode,
            scan = scan,
            agentPath = agentPath,
            availableShells = availableShells,
        )
    }

    private fun resolveRemotePrefix(
        cwd: String,
        sessionMeta: AgentSessionMeta,
        requestUserInputMode: RequestUserInputMode,
        scan: RemoteContextScan?,
        agentPath: List<Int>,
        availableShells: List<String>,
    ): AgentContextPrefix {
        val globalInstructions = mutableListOf<AgentsMdInstruction>()
        val projectInstructions = mutableListOf<AgentsMdInstruction>()
        var remainingProjectBytes = RemoteProjectDocMaxBytes

        val uniqueSkills = linkedMapOf<String, AvailableSkill>()

        val documents = when (scan) {
            is RemoteContextScan.Available -> scan.documents
            is RemoteContextScan.WorkingDirectoryMissing -> scan.userDocuments.filter { it.scope == "user" }
            is RemoteContextScan.Offline, null -> emptyList()
        }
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
            cwd = scan?.qualifiedCwd?.path ?: cwd,
            agentMd = AgentsMdInstructions(
                globalInstructions = globalInstructions,
                projectInstructions = projectInstructions,
            ),
            availableSkills = sortedSkills,
            sessionMeta = sessionMeta,
            requestUserInputMode = requestUserInputMode,
            offlineContext = scan as? RemoteContextScan.Offline,
            qualifiedCwd = scan?.qualifiedCwd,
            workingDirectoryMissing = scan is RemoteContextScan.WorkingDirectoryMissing,
            contextScanTruncated = scan?.truncated == true,
            agentPath = agentPath,
            availableShells = availableShells,
        )
    }
}
