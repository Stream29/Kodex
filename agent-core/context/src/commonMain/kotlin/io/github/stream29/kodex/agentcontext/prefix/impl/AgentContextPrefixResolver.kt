@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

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
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.io.files.Path

public actual class AgentContextPrefixResolver actual constructor(
    private val contextSources: AgentContextSourceSettings,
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
                if (workspaceScan != null) workspaceScan(contextSources)
                else checkNotNull(remoteContextProvider).invoke(agentId, cwd, contextSources)
            } catch (failure: CancellationException) {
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

        for (doc in orderContextDocuments(documents)) {
            when (doc.kind) {
                "agents_md", "agents_override_md" -> {
                    val sourcePath = Path(doc.path)
                    if (doc.scope == "user") {
                        if (doc.content.isBlank()) continue
                        globalInstructions += AgentsMdInstruction(
                            source = sourcePath,
                            text = doc.content,
                            environmentId = doc.environmentId,
                            environmentName = doc.environmentName,
                            customRootIndex = doc.customRootIndex,
                        )
                    } else {
                        val step = projectBudget.consumeProjectInstruction(doc.content)
                        projectBudget = step.nextBudget
                        val acceptedText = step.acceptedContent ?: continue
                        projectInstructions += AgentsMdInstruction(
                            source = sourcePath,
                            text = acceptedText,
                            environmentId = doc.environmentId,
                            environmentName = doc.environmentName,
                            customRootIndex = doc.customRootIndex,
                        )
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
                            authorityId = doc.environmentId?.takeIf(String::isNotBlank) ?: "remote",
                            scope = scope,
                            root = skillRoot,
                        ),
                        environmentId = doc.environmentId,
                        environmentName = doc.environmentName,
                        customRootIndex = doc.customRootIndex,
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

private data class IndexedRemoteDocument(
    val document: RemoteContextDocument,
    val group: Int,
    val order: Int,
)

private fun orderContextDocuments(documents: List<RemoteContextDocument>): List<RemoteContextDocument> {
    if (documents.size <= 1) return documents
    val indexed = documents.mapIndexedTo(ArrayList(documents.size)) { index, document ->
        IndexedRemoteDocument(document, document.groupOrder(), index)
    }
    indexed.sortWith(RemoteDocumentComparator)
    return indexed.map { it.document }
}

private val RemoteDocumentComparator: Comparator<IndexedRemoteDocument> =
    compareBy<IndexedRemoteDocument> { it.group }
        .thenBy {
            if (it.group == GroupCustomUserInstructions || it.group == GroupCustomUserSkills) {
                it.document.customRootIndex ?: -1
            } else {
                0
            }
        }
        .thenBy { if (it.group == GroupCustomUserSkills) it.document.path else "" }
        .thenBy { it.order }

private fun RemoteContextDocument.groupOrder(): Int = when (kind) {
    "agents_md", "agents_override_md" -> when {
        scope != "user" -> GroupProjectInstructions
        customRootIndex == null -> GroupBuiltInUserInstructions
        else -> GroupCustomUserInstructions
    }
    "skill" -> when {
        scope != "user" -> GroupProjectSkills
        customRootIndex == null -> GroupBuiltInUserSkills
        else -> GroupCustomUserSkills
    }
    else -> GroupOther
}

private const val GroupBuiltInUserInstructions: Int = 0
private const val GroupCustomUserInstructions: Int = 1
private const val GroupProjectInstructions: Int = 2
private const val GroupBuiltInUserSkills: Int = 3
private const val GroupCustomUserSkills: Int = 4
private const val GroupProjectSkills: Int = 5
private const val GroupOther: Int = 6
