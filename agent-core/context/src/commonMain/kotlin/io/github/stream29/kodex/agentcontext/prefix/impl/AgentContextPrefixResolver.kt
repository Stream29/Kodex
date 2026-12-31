@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentcontext.prefix.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.sources.resolveBuiltInContextDocuments
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.env.protocol.QualifiedCwd
import kotlin.coroutines.cancellation.CancellationException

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
        val resolved = resolveBuiltInContextDocuments(documents)
        return AgentContextPrefix(
            qualifiedCwd = qualifiedCwd,
            sessionMeta = sessionMeta,
            agentMd = resolved.instructions,
            availableSkills = resolved.availableSkills,
            availableShells = availableShellsProvider?.invoke(cwd.environmentId).orEmpty(),
        )
    }
}
