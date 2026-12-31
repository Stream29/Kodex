package io.github.stream29.kodex.agentcontext.prefix.sources

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.orderContextDocuments
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.ProjectInstructionBudget
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.consumeProjectInstruction
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentcontext.skill.parseFrontmatter
import io.github.stream29.kodex.agentcontext.skill.parseRemoteSkillFrontmatter
import io.github.stream29.kodex.agentcontext.skill.rank
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.estimateUtf8BytesTokens
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.utf8ByteLength
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import kotlinx.io.files.Path

public actual fun groupContextTargets(
    cwdEnvironmentId: String,
    customRoots: List<AgentCwd>,
): GroupedContextTargets {
    require(cwdEnvironmentId.isNotBlank()) {
        "cwdEnvironmentId must not be blank."
    }
    val workspaceRoots = mutableListOf<IndexedContextCustomRoot>()
    val remotes = LinkedHashMap<String, MutableList<IndexedContextCustomRoot>>()
    for ((index, root) in customRoots.withIndex()) {
        val entry = IndexedContextCustomRoot(globalIndex = index, root = root)
        if (root.environmentId == cwdEnvironmentId) {
            workspaceRoots += entry
        } else {
            remotes.getOrPut(root.environmentId) { mutableListOf() } += entry
        }
    }
    return GroupedContextTargets(
        workspaceCustomRoots = workspaceRoots,
        remoteGroups = remotes.entries.map { (envId, roots) ->
            RemoteContextRootGroup(environmentId = envId, roots = roots)
        },
    )
}

public actual fun planBuiltInContextScan(
    baseSources: AgentContextSourceSettings,
    cwdEnvironmentId: String,
    customRoots: List<AgentCwd>,
): BuiltInContextScanPlan {
    val targets = groupContextTargets(cwdEnvironmentId, customRoots)
    val localRoots = targets.workspaceCustomRoots
    val workspaceSources = if (customRoots.isNotEmpty() || baseSources.customSources.isEmpty()) {
        baseSources.copy(customSources = localRoots.map { AgentContextCustomSource(it.root.path) })
    } else {
        baseSources
    }
    val workspaceCustomRootIndices = if (customRoots.isNotEmpty()) {
        localRoots.map { it.globalIndex }
    } else {
        workspaceSources.customSources.indices.toList()
    }
    return BuiltInContextScanPlan(
        workspaceEnvironmentId = cwdEnvironmentId,
        workspaceSources = workspaceSources,
        workspaceCustomRootIndices = workspaceCustomRootIndices,
        remoteGroups = targets.remoteGroups,
    )
}

public actual fun resolveBuiltInContextDocuments(
    documents: List<RemoteContextDocument>,
): ResolvedBuiltInContextDocuments {
    if (documents.isEmpty()) {
        return ResolvedBuiltInContextDocuments(
            instructions = emptyList(),
            availableSkills = emptyList(),
            projectBudgetTruncated = false,
        )
    }
    val globalInstructions = mutableListOf<AgentsMdInstruction>()
    val projectInstructions = mutableListOf<AgentsMdInstruction>()
    var projectBudget = ProjectInstructionBudget()
    val uniqueSkills = linkedMapOf<String, AvailableSkill>()

    for (doc in orderContextDocuments(documents)) {
        when (doc.kind) {
            KindAgentsMd, KindAgentsOverrideMd -> {
                val sourcePath = Path(doc.path)
                if (doc.scope == ScopeUser) {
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
            KindSkill -> {
                val skillPath = Path(doc.path)
                val frontmatter = parseFrontmatter(doc.content, skillPath) ?: continue
                val scope = if (doc.scope == ScopeUser) SkillScope.User else SkillScope.Repo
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
    return ResolvedBuiltInContextDocuments(
        instructions = globalInstructions + projectInstructions,
        availableSkills = sortedSkills,
        projectBudgetTruncated = projectBudget.truncated,
    )
}

public actual fun resolveAcpRemoteContextDocuments(
    documents: List<RemoteContextDocument>,
    cwdEnvironmentId: String?,
): ResolvedAcpRemoteContextDocuments {
    require(cwdEnvironmentId == null || cwdEnvironmentId.isNotBlank()) {
        "cwdEnvironmentId must not be blank when provided."
    }
    if (documents.isEmpty()) {
        return ResolvedAcpRemoteContextDocuments(
            instructions = emptyList(),
            skills = emptyList(),
        )
    }
    val instructions = mutableListOf<ResolvedAcpRemoteInstruction>()
    val uniqueSkills = linkedMapOf<String, ResolvedAcpRemoteSkill>()
    for (doc in orderContextDocuments(documents)) {
        if (cwdEnvironmentId != null && !doc.isProvableAcpRemoteDocument(cwdEnvironmentId)) {
            continue
        }
        val envLabel = doc.environmentName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel
        val sourceLabel = formatEnvironmentDirectory(envLabel, doc.path)
        when (doc.kind) {
            KindAgentsMd, KindAgentsOverrideMd -> {
                if (doc.content.isNotBlank()) {
                    instructions += ResolvedAcpRemoteInstruction(
                        source = sourceLabel,
                        text = doc.content,
                        path = doc.path,
                        environmentId = doc.environmentId,
                        environmentName = doc.environmentName,
                        customRootIndex = doc.customRootIndex,
                    )
                }
            }
            KindSkill -> {
                val parsed = parseRemoteSkillFrontmatter(doc.content, doc.path) ?: continue
                uniqueSkills[parsed.name] = ResolvedAcpRemoteSkill(
                    name = parsed.name,
                    description = parsed.description,
                    source = sourceLabel,
                    path = doc.path,
                    environmentId = doc.environmentId,
                    environmentName = doc.environmentName,
                    customRootIndex = doc.customRootIndex,
                )
            }
        }
    }
    val skills = uniqueSkills.values.sortedWith(
        compareBy<ResolvedAcpRemoteSkill> { it.name }.thenBy { it.source },
    )
    return ResolvedAcpRemoteContextDocuments(
        instructions = instructions,
        skills = skills,
    )
}

public actual fun inspectBuiltInContextSources(
    documents: List<RemoteContextDocument>,
    scanOutcome: ContextSourceScanOutcome,
    sanitize: (String) -> String,
    maxItems: Int,
    maxSanitizedBytes: Long,
): InspectedContextSources {
    require(scanOutcome.expectedTargetCount >= 1) {
        "Built-in context source inspection requires at least one expected target."
    }
    require(scanOutcome.readableTargetCount > 0 || documents.isEmpty()) {
        "Documents must be empty when no target environment was readable."
    }
    require(maxItems > 0) { "maxItems must be positive: $maxItems." }
    require(maxSanitizedBytes > 0L) { "maxSanitizedBytes must be positive: $maxSanitizedBytes." }

    if (scanOutcome.readableTargetCount == 0) {
        val issues = collectInspectionIssues(
            scanOutcome = scanOutcome,
            projectBudgetTruncated = false,
            snapshotLimitReached = false,
        )
        return InspectedContextSources(
            coverage = InspectedContextSourcesCoverage.Unavailable,
            issues = issues,
            items = emptyList(),
            totalSanitizedUtf8Bytes = 0L,
            projectBudgetTruncated = false,
            snapshotLimitReached = false,
        )
    }

    val resolved = resolveBuiltInContextDocuments(documents)
    val candidates = ArrayList<InspectionCandidate>(resolved.availableSkills.size + resolved.instructions.size)
    // Built-in order matches renderBuiltIn(): accepted skills first, then accepted AGENTS.md slices.
    for (skill in resolved.availableSkills) {
        val sourceLabel = formatBuiltInContextSourceLabel(
            environmentId = skill.environmentId,
            environmentName = skill.environmentName,
            path = skill.path.toString(),
        )
        candidates += InspectionCandidate(
            kind = InspectedContextSourceKind.Skill,
            rawText = "${skill.name}\n${skill.description}\n$sourceLabel",
            sourceEnvironmentId = skill.environmentId,
        )
    }
    for (instruction in resolved.instructions) {
        val sourceLabel = formatBuiltInContextSourceLabel(
            environmentId = instruction.environmentId,
            environmentName = instruction.environmentName,
            path = instruction.source.toString(),
        )
        candidates += InspectionCandidate(
            kind = InspectedContextSourceKind.AgentsMd,
            rawText = "$sourceLabel\n${instruction.text}",
            sourceEnvironmentId = instruction.environmentId,
        )
    }

    return finalizeInspectedContextSources(
        candidates = candidates,
        scanOutcome = scanOutcome,
        projectBudgetTruncated = resolved.projectBudgetTruncated,
        sanitize = sanitize,
        maxItems = maxItems,
        maxSanitizedBytes = maxSanitizedBytes,
    )
}

public actual fun inspectAcpContextSources(
    cwdEnvironmentId: String,
    documents: List<RemoteContextDocument>,
    scanOutcome: ContextSourceScanOutcome,
    sanitize: (String) -> String,
    maxItems: Int,
    maxSanitizedBytes: Long,
): InspectedContextSources {
    require(cwdEnvironmentId.isNotBlank()) {
        "cwdEnvironmentId must not be blank for ACP context source inspection."
    }
    require(!scanOutcome.workingDirectoryMissing) {
        "ACP context source inspection never scans the working directory and cannot report workingDirectoryMissing."
    }
    require(scanOutcome.readableTargetCount > 0 || documents.isEmpty()) {
        "Documents must be empty when no remote custom-root environment was readable."
    }
    require(maxItems > 0) { "maxItems must be positive: $maxItems." }
    require(maxSanitizedBytes > 0L) { "maxSanitizedBytes must be positive: $maxSanitizedBytes." }

    if (scanOutcome.expectedTargetCount == 0) {
        val issues = collectInspectionIssues(
            scanOutcome = scanOutcome,
            projectBudgetTruncated = false,
            snapshotLimitReached = false,
        )
        return InspectedContextSources(
            coverage = if (issues.isEmpty()) {
                InspectedContextSourcesCoverage.Complete
            } else {
                InspectedContextSourcesCoverage.Partial
            },
            issues = issues,
            items = emptyList(),
            totalSanitizedUtf8Bytes = 0L,
            projectBudgetTruncated = false,
            snapshotLimitReached = false,
        )
    }
    if (scanOutcome.readableTargetCount == 0) {
        val issues = collectInspectionIssues(
            scanOutcome = scanOutcome,
            projectBudgetTruncated = false,
            snapshotLimitReached = false,
        )
        return InspectedContextSources(
            coverage = InspectedContextSourcesCoverage.Unavailable,
            issues = issues,
            items = emptyList(),
            totalSanitizedUtf8Bytes = 0L,
            projectBudgetTruncated = false,
            snapshotLimitReached = false,
        )
    }

    val resolved = resolveAcpRemoteContextDocuments(
        documents = documents,
        cwdEnvironmentId = cwdEnvironmentId,
    )
    val candidates = ArrayList<InspectionCandidate>(resolved.instructions.size + resolved.skills.size)
    // ACP remote order matches AcpRemoteSnapshot: remote custom-root instructions first, then remote skills.
    for (instruction in resolved.instructions) {
        candidates += InspectionCandidate(
            kind = InspectedContextSourceKind.AgentsMd,
            rawText = "${instruction.source}\n${instruction.text}",
            sourceEnvironmentId = instruction.environmentId,
        )
    }
    for (skill in resolved.skills) {
        candidates += InspectionCandidate(
            kind = InspectedContextSourceKind.Skill,
            rawText = "${skill.name}\n${skill.description}\n${skill.source}",
            sourceEnvironmentId = skill.environmentId,
        )
    }

    return finalizeInspectedContextSources(
        candidates = candidates,
        scanOutcome = scanOutcome,
        projectBudgetTruncated = false,
        sanitize = sanitize,
        maxItems = maxItems,
        maxSanitizedBytes = maxSanitizedBytes,
    )
}

private data class InspectionCandidate(
    val kind: InspectedContextSourceKind,
    val rawText: String,
    val sourceEnvironmentId: String?,
)

private fun finalizeInspectedContextSources(
    candidates: List<InspectionCandidate>,
    scanOutcome: ContextSourceScanOutcome,
    projectBudgetTruncated: Boolean,
    sanitize: (String) -> String,
    maxItems: Int,
    maxSanitizedBytes: Long,
): InspectedContextSources {
    val accepted = ArrayList<InspectedContextSourceItem>(minOf(candidates.size, maxItems))
    var totalSanitizedBytes = 0L
    var snapshotLimitReached = false

    for (candidate in candidates) {
        if (accepted.size >= maxItems) {
            snapshotLimitReached = true
            break
        }
        val sanitized = sanitize(candidate.rawText)
        val sanitizedUtf8Bytes = utf8ByteLength(sanitized)
        if (sanitizedUtf8Bytes > maxSanitizedBytes - totalSanitizedBytes) {
            snapshotLimitReached = true
            break
        }
        totalSanitizedBytes += sanitizedUtf8Bytes
        val estimatedTokens = estimateUtf8BytesTokens(sanitizedUtf8Bytes)
        accepted += InspectedContextSourceItem(
            index = accepted.size,
            kind = candidate.kind,
            estimatedTokens = estimatedTokens,
            sanitizedUtf8Bytes = sanitizedUtf8Bytes,
            sanitizedText = sanitized,
            sourceEnvironmentId = candidate.sourceEnvironmentId,
        )
    }

    val issues = collectInspectionIssues(
        scanOutcome = scanOutcome,
        projectBudgetTruncated = projectBudgetTruncated,
        snapshotLimitReached = snapshotLimitReached,
    )
    val coverage = if (issues.isEmpty()) {
        InspectedContextSourcesCoverage.Complete
    } else {
        InspectedContextSourcesCoverage.Partial
    }
    return InspectedContextSources(
        coverage = coverage,
        issues = issues,
        items = accepted,
        totalSanitizedUtf8Bytes = totalSanitizedBytes,
        projectBudgetTruncated = projectBudgetTruncated,
        snapshotLimitReached = snapshotLimitReached,
    )
}

private fun collectInspectionIssues(
    scanOutcome: ContextSourceScanOutcome,
    projectBudgetTruncated: Boolean,
    snapshotLimitReached: Boolean,
): List<InspectedContextSourcesIssue> = buildList {
    if (scanOutcome.workingDirectoryMissing) add(InspectedContextSourcesIssue.WorkingDirectoryMissing)
    if (scanOutcome.environmentOffline) add(InspectedContextSourcesIssue.EnvironmentOffline)
    if (scanOutcome.scanTruncated) add(InspectedContextSourcesIssue.ScanTruncated)
    if (scanOutcome.optionalSourceFailed) add(InspectedContextSourcesIssue.OptionalSourceFailed)
    if (scanOutcome.mergeTailDropped) add(InspectedContextSourcesIssue.MergeTailDropped)
    if (projectBudgetTruncated) add(InspectedContextSourcesIssue.ProjectBudgetTruncated)
    if (snapshotLimitReached) add(InspectedContextSourcesIssue.SnapshotLimitReached)
}

private fun RemoteContextDocument.isProvableAcpRemoteDocument(cwdEnvironmentId: String): Boolean =
    scope == ScopeUser &&
        customRootIndex != null &&
        !environmentId.isNullOrBlank() &&
        environmentId != cwdEnvironmentId

private fun formatBuiltInContextSourceLabel(
    environmentId: String?,
    environmentName: String?,
    path: String,
): String {
    val label = environmentName?.takeIf(String::isNotBlank)
        ?: UnknownEnvironmentLabel.takeIf { !environmentId.isNullOrBlank() }
    return formatEnvironmentDirectory(label, path)
}

private const val ScopeUser: String = "user"
private const val KindAgentsMd: String = "agents_md"
private const val KindAgentsOverrideMd: String = "agents_override_md"
private const val KindSkill: String = "skill"
