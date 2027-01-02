package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.mergeContextDocumentsWithStatus
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentcontext.prefix.sources.groupContextTargets
import io.github.stream29.kodex.agentcontext.prefix.sources.planBuiltInContextScan
import io.github.stream29.kodex.agentcontext.prefix.sources.resolveAcpRemoteContextDocuments
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.WorkspaceMount
import io.github.stream29.kodex.agentruntime.composition.WorkspaceOwner
import io.github.stream29.kodex.agentruntime.composition.WorkspaceScan
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AcpRemoteInstruction
import io.github.stream29.kodex.agentstate.contract.AcpRemoteSkill
import io.github.stream29.kodex.agentstate.contract.AcpRemoteSnapshot
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.TurnContextPrefixSource
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val workspaceContextLogger = KotlinLogging.logger {}

private data class ContextSourceSnapshotKey(
    val baseSources: AgentContextSourceSettings,
    val customContextRoots: List<AgentCwd>,
)

/** Per-Agent context prefix and remote workspace scanner shared across sampling and compaction layers. */
internal class WorkspaceContextSourceFactory(
    private val agentId: AgentId,
    private val dependencies: KodexAgentDependencies,
    private val workspace: TurnWorkspace?,
    private val currentFrontier: suspend () -> MainTrackFrontier,
) {
    private val baseContextSources = dependencies.contextSources.copy(
        customSources = dependencies.contextSources.customSources.toList(),
    )
    private val customContextRoots = dependencies.customContextRoots.toList()
    private val contextSourceSnapshotKey = ContextSourceSnapshotKey(baseContextSources, customContextRoots)
    private val prefixResolver = AgentContextPrefixResolver(
        contextSources = baseContextSources,
        cwdEnvironmentName = dependencies.cwdEnvironmentName,
        agentPathProvider = dependencies.loadAgentPath,
        remoteContextProvider = dependencies.remoteContextProvider,
        availableShellsProvider = dependencies.availableShellsProvider,
    )

    val prefixSource: AgentContextPrefixSource = AgentContextPrefixSource { settings, includeWorkspaceDocs ->
        prefixResolver.resolve(settings, agentId, includeWorkspaceDocs)
    }
    private val prefixCache = TurnContextPrefixSource(prefixSource)

    fun workspacePrefix(waitForConnection: Boolean): AgentContextPrefixSource {
        if (workspace == null && dependencies.remoteContextProvider == null && customContextRoots.isEmpty()) {
            return prefixCache
        }
        return object : AgentContextPrefixSource {
            override val hasRemoteWorkspace: Boolean get() = true

            override suspend fun resolve(
                settings: KodexAgentSettings,
                includeWorkspaceDocs: Boolean,
            ): AgentContextPrefix {
                if (!includeWorkspaceDocs) return prefixCache.resolve(settings, false)
                val remote = workspace ?: return prefixSource.resolve(settings)
                val targets = groupContextTargets(settings.cwd.environmentId, customContextRoots)
                val participatingEnvIds = buildList(1 + targets.remoteGroups.size) {
                    add(settings.cwd.environmentId)
                    for (group in targets.remoteGroups) add(group.environmentId)
                }
                val mount = remote.mount()
                val initialOwners = mount?.let { lookupOwners(it, remote, participatingEnvIds) }
                val initialGenerations = initialOwners?.allOnlineGenerationsOrNull(participatingEnvIds)
                val initialDisplayNames = initialOwners?.allOnlineDisplayNamesOrNull(participatingEnvIds)
                return prefixCache.resolveWorkspace(
                    settings = settings,
                    mount = mount,
                    generations = initialGenerations,
                    sourceKey = contextSourceSnapshotKey,
                    displayNames = initialDisplayNames,
                ) {
                    if (mount == null) {
                        return@resolveWorkspace TurnContextPrefixSource.WorkspaceProjection(
                            prefixResolver.resolve(settings, agentId, includeWorkspaceDocs = false),
                            generations = null,
                        )
                    }
                    val owners = checkNotNull(initialOwners)
                    val expected = currentFrontier()
                    suspend fun checkAccess() {
                        currentCoroutineContext().ensureActive()
                        if (currentFrontier() != expected) {
                            throw RecoverableTurnInterruptionException("Workspace projection lost its execution frontier.")
                        }
                        remote.checkMount(mount)
                    }
                    var workspaceSucceeded = false
                    var allTargetsSucceeded = true
                    var scanTruncated = false
                    var mergeIncomplete = false
                    var mergedDocs: List<RemoteContextDocument> = emptyList()
                    val scannedGenerations = LinkedHashMap<String, Long>(participatingEnvIds.size)
                    val scannedDisplayNames = LinkedHashMap<String, String?>(participatingEnvIds.size)
                    val resolved = try {
                        prefixResolver.resolve(settings, agentId) scan@{ baseSources ->
                            checkAccess()
                            val workspaceEnvId = settings.cwd.environmentId
                            val plan = planBuiltInContextScan(baseSources, workspaceEnvId, customContextRoots)
                            val workspaceResult = scanOneContextTarget(
                                mount = mount, remote = remote, envId = workspaceEnvId,
                                initialOwner = owners[workspaceEnvId], lookupFresh = false,
                                waitForConnection = waitForConnection, checkAccess = ::checkAccess,
                            ) { owner, generation ->
                                mount.scan(
                                    agentId = agentId, cwd = settings.cwd, sources = plan.workspaceSources,
                                    expectedGeneration = generation, customRootIndices = plan.workspaceCustomRootIndices,
                                    environmentName = owner.displayName,
                                )
                            }
                            if (workspaceResult != null) {
                                val (usedOwner, scan) = workspaceResult
                                val docs = checkNotNull(scan.documents)
                                val usedGeneration = checkNotNull(usedOwner.generation)
                                workspaceSucceeded = true
                                if (scan.truncated) {
                                    scanTruncated = true
                                    workspaceContextLogger.warn {
                                        "Context scan was truncated for agent $agentId on workspace environment; keeping projection request-local."
                                    }
                                }
                                val merged = mergeContextDocumentsWithStatus(mergedDocs, docs)
                                if (merged.tailDropped) {
                                    mergeIncomplete = true
                                    workspaceContextLogger.warn {
                                        "Context merge dropped tail entries for agent $agentId after scanning workspace environment."
                                    }
                                }
                                mergedDocs = merged.documents
                                scannedGenerations[workspaceEnvId] = usedGeneration
                                scannedDisplayNames[workspaceEnvId] = usedOwner.displayName
                            } else {
                                allTargetsSucceeded = false
                            }
                            for (group in plan.remoteGroups) {
                                val envId = group.environmentId
                                val remoteResult = scanOneContextTarget(
                                    mount = mount, remote = remote, envId = envId,
                                    initialOwner = owners[envId], lookupFresh = true,
                                    waitForConnection = waitForConnection, checkAccess = ::checkAccess,
                                ) { owner, generation ->
                                    mount.scanCustomRoots(
                                        agentId = agentId, environmentId = envId,
                                        customSources = group.customSources, customRootIndices = group.customRootIndices,
                                        expectedGeneration = generation, environmentName = owner.displayName,
                                    )
                                }
                                if (remoteResult != null) {
                                    val (usedOwner, scan) = remoteResult
                                    val docs = checkNotNull(scan.documents)
                                    val usedGeneration = checkNotNull(usedOwner.generation)
                                    if (scan.truncated) {
                                        scanTruncated = true
                                        workspaceContextLogger.warn {
                                            "Context scan was truncated for agent $agentId on remote custom root environment; keeping projection request-local."
                                        }
                                    }
                                    val merged = mergeContextDocumentsWithStatus(mergedDocs, docs)
                                    if (merged.tailDropped) {
                                        mergeIncomplete = true
                                        workspaceContextLogger.warn {
                                            "Context merge dropped tail entries for agent $agentId after scanning remote custom roots."
                                        }
                                    }
                                    mergedDocs = merged.documents
                                    scannedGenerations[envId] = usedGeneration
                                    scannedDisplayNames[envId] = usedOwner.displayName
                                } else {
                                    allTargetsSucceeded = false
                                }
                            }
                            if (!workspaceSucceeded && mergedDocs.isEmpty()) null else mergedDocs
                        }
                    } catch (failure: IllegalStateException) {
                        failure.propagateRecoveryFence()
                        (failure.cause as? Exception)?.propagateRecoveryFence()
                        throw failure
                    }
                    checkAccess()
                    val stable = allTargetsSucceeded && !scanTruncated && !mergeIncomplete && verifyStableOwners(
                        mount, remote, participatingEnvIds, scannedGenerations, scannedDisplayNames,
                    )
                    TurnContextPrefixSource.WorkspaceProjection(
                        prefix = resolved,
                        generations = if (stable) scannedGenerations.toMap() else null,
                        displayNames = if (stable) scannedDisplayNames.toMap() else null,
                    )
                }
            }

            override suspend fun resolveAcpRemote(settings: KodexAgentSettings): AcpRemoteSnapshot {
                val targets = groupContextTargets(settings.cwd.environmentId, customContextRoots)
                if (targets.remoteGroups.isEmpty()) return AcpRemoteSnapshot(complete = true)
                val remote = workspace ?: return AcpRemoteSnapshot(complete = false)
                val remoteEnvIds = targets.remoteGroups.map { it.environmentId }
                val mount = remote.mount() ?: return AcpRemoteSnapshot(complete = false)
                val initialOwners = lookupOwners(mount, remote, remoteEnvIds)
                val initialGenerations = initialOwners.allOnlineGenerationsOrNull(remoteEnvIds)
                val initialDisplayNames = initialOwners.allOnlineDisplayNamesOrNull(remoteEnvIds)
                return prefixCache.resolveAcpRemoteWorkspace(
                    settings = settings, mount = mount, generations = initialGenerations,
                    sourceKey = contextSourceSnapshotKey, displayNames = initialDisplayNames,
                ) {
                    val expected = currentFrontier()
                    suspend fun checkAccess() {
                        currentCoroutineContext().ensureActive()
                        if (currentFrontier() != expected) {
                            throw RecoverableTurnInterruptionException("ACP remote context projection lost its execution frontier.")
                        }
                        remote.checkMount(mount)
                    }
                    var complete = true
                    var mergedDocs: List<RemoteContextDocument> = emptyList()
                    val scannedGenerations = LinkedHashMap<String, Long>(remoteEnvIds.size)
                    val scannedDisplayNames = LinkedHashMap<String, String?>(remoteEnvIds.size)
                    for ((index, group) in targets.remoteGroups.withIndex()) {
                        val envId = group.environmentId
                        val remoteResult = scanOneContextTarget(
                            mount = mount, remote = remote, envId = envId,
                            initialOwner = initialOwners[envId], lookupFresh = index > 0,
                            waitForConnection = false, checkAccess = ::checkAccess,
                        ) { owner, generation ->
                            mount.scanCustomRoots(
                                agentId = agentId, environmentId = envId,
                                customSources = group.customSources, customRootIndices = group.customRootIndices,
                                expectedGeneration = generation, environmentName = owner.displayName,
                            )
                        }
                        if (remoteResult != null) {
                            val (usedOwner, scan) = remoteResult
                            val docs = checkNotNull(scan.documents)
                            val usedGeneration = checkNotNull(usedOwner.generation)
                            if (scan.truncated) complete = false
                            val merged = mergeContextDocumentsWithStatus(mergedDocs, docs)
                            if (merged.tailDropped) {
                                complete = false
                                workspaceContextLogger.warn { "ACP remote context merge dropped tail entries for agent $agentId." }
                            }
                            mergedDocs = merged.documents
                            scannedGenerations[envId] = usedGeneration
                            scannedDisplayNames[envId] = usedOwner.displayName
                        } else {
                            complete = false
                        }
                    }
                    checkAccess()
                    val stable = complete && verifyStableOwners(mount, remote, remoteEnvIds, scannedGenerations, scannedDisplayNames)
                    TurnContextPrefixSource.AcpRemoteProjection(
                        snapshot = buildAcpRemoteSnapshot(mergedDocs, complete),
                        generations = if (stable) scannedGenerations.toMap() else null,
                        displayNames = if (stable) scannedDisplayNames.toMap() else null,
                    )
                }
            }
        }
    }
}

private suspend fun lookupOwners(mount: WorkspaceMount, remote: TurnWorkspace, envIds: List<String>): Map<String, WorkspaceOwner?> =
    LinkedHashMap<String, WorkspaceOwner?>(envIds.size).apply { for (envId in envIds) put(envId, remote.lookup(mount, envId)) }

private fun Map<String, WorkspaceOwner?>.allOnlineGenerationsOrNull(envIds: List<String>): Map<String, Long>? =
    LinkedHashMap<String, Long>(envIds.size).apply {
        for (envId in envIds) put(envId, this@allOnlineGenerationsOrNull[envId]?.generation ?: return null)
    }

private fun Map<String, WorkspaceOwner?>.allOnlineDisplayNamesOrNull(envIds: List<String>): Map<String, String?>? =
    LinkedHashMap<String, String?>(envIds.size).apply {
        for (envId in envIds) {
            val owner = this@allOnlineDisplayNamesOrNull[envId] ?: return null
            if (owner.generation == null) return null
            put(envId, owner.displayName)
        }
    }

private suspend fun scanOneContextTarget(
    mount: WorkspaceMount, remote: TurnWorkspace, envId: String, initialOwner: WorkspaceOwner?,
    lookupFresh: Boolean, waitForConnection: Boolean, checkAccess: suspend () -> Unit,
    invokeScan: suspend (owner: WorkspaceOwner, generation: Long) -> WorkspaceScan,
): Pair<WorkspaceOwner, WorkspaceScan>? {
    val seed = if (lookupFresh) remote.lookup(mount, envId) else initialOwner
    val owner = if (waitForConnection) remote.select(mount, envId, seed, null, null) else seed
    checkAccess()
    val firstGeneration = owner?.generation ?: return null
    val firstScan = invokeScan(owner, firstGeneration)
    checkAccess()
    if (firstScan.documents != null) return owner to firstScan
    if (!waitForConnection || !firstScan.offlineBeforeDispatch) return null
    val replacement = remote.replacement(mount, envId, firstGeneration, null)
    checkAccess()
    val nextGeneration = replacement?.generation ?: return null
    val secondScan = invokeScan(replacement, nextGeneration)
    checkAccess()
    return if (secondScan.documents != null) replacement to secondScan else null
}

private suspend fun verifyStableOwners(
    mount: WorkspaceMount, remote: TurnWorkspace, participatingEnvIds: List<String>,
    scannedGenerations: Map<String, Long>, scannedDisplayNames: Map<String, String?>,
): Boolean {
    if (scannedGenerations.size != participatingEnvIds.size) return false
    for (envId in participatingEnvIds) {
        val expectedGeneration = scannedGenerations[envId] ?: return false
        val expectedDisplayName = scannedDisplayNames[envId]
        val current = remote.lookup(mount, envId) ?: return false
        if (current.generation != expectedGeneration || current.displayName != expectedDisplayName) return false
    }
    return true
}

private fun buildAcpRemoteSnapshot(documents: List<RemoteContextDocument>, complete: Boolean): AcpRemoteSnapshot {
    val resolved = resolveAcpRemoteContextDocuments(documents)
    return AcpRemoteSnapshot(
        instructions = resolved.instructions.map { AcpRemoteInstruction(source = it.source, text = it.text) },
        skills = resolved.skills.map { AcpRemoteSkill(name = it.name, description = it.description, source = it.source) },
        complete = complete,
    )
}
