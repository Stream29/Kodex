@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPort
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPresentation
import io.github.stream29.kodex.app.agent.contract.ComposerRuntimePort
import io.github.stream29.kodex.app.agent.contract.ComposerSubmitPort
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.cli.agent.createComposerViewModel
import io.github.stream29.kodex.cli.newsession.NewSessionDraftPort
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

public actual class RpcSessionDraft actual constructor(
    private val initialWorkingDirectory: String,
    private val views: RpcSessionViews,
    private val global: RpcGlobalSettings,
    ownerScope: CoroutineScope,
    initialEnvironmentId: String,
) : NewSessionDraftPort {
    private val normalizedInitialEnvironmentId: String =
        initialEnvironmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
    private val submission = Mutex()
    private data class DraftLocation(val environmentId: String, val path: String, val revision: Long)
    private val location = MutableStateFlow(DraftLocation(normalizedInitialEnvironmentId, initialWorkingDirectory, 0))
    private val owner = SupervisorJob(requireNotNull(ownerScope.coroutineContext[Job]) {
        "A draft requires an explicit coroutine owner."
    })
    private val composerScope = CoroutineScope(ownerScope.coroutineContext + owner)
    actual override val environmentId: StateFlow<String> = location.projectState { it.environmentId }
    actual override val environments: StateFlow<List<EnvironmentDescriptor>> = global.environments
    actual override val settings: StateFlow<KodexAgentSettings> =
        combine(global.settings.projectState { it.newSession }, location) { defaults, loc -> project(defaults, loc.path) }
            .stateIn(composerScope, SharingStarted.Eagerly, project(global.settings.value.newSession, initialWorkingDirectory))

    private fun project(defaults: KodexNewSessionSettings, cwd: String): KodexAgentSettings =
        KodexAgentSettings(
            model = defaults.model,
            reasoning = Reasoning(effort = defaults.reasoningEffort),
            serviceTier = defaults.serviceTier,
            requestUserInputMode = defaults.requestUserInputMode,
            cwd = cwd,
        )
    actual override val composer: ComposerViewModel = createComposerViewModel(
        ownerId = ComposerOwnerId("session-draft"),
        dependencies = object : ComposerDependencies {
            override val runtime = object : ComposerRuntimePort {
                override val running = MutableStateFlow(false)
                override val pendingSteer = MutableStateFlow(emptyList<io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit.Steerable>())
            }
            override val submit = ComposerSubmitPort { _, _ ->
                error("A draft must be submitted through its New Session owner.")
            }
            override val requestInput = object : ComposerRequestInputPort {
                override val presentation = MutableStateFlow<ComposerRequestInputPresentation>(
                    ComposerRequestInputPresentation.None,
                )
            }
            override val failures = ComposerFailureReporter { _, _ -> }
        },
        ownerScope = composerScope,
    )
    private var closed = false

    init {
        owner.invokeOnCompletion { close() }
    }

    private fun checkOpen() {
        check(!closed) { "The draft is closed." }
        owner.ensureActive()
    }

    actual override suspend fun <F> editDefaults(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) {
        checkOpen()
        val initial = select(global.settings.value.newSession)
        check(global.settings.editField(initial, { select(it.newSession) }, { it.copy(newSession = replace(it.newSession)) }) {
            checkOpen()
            global.ensureActive()
        }) { "The edited field changed. Review the latest value." }
    }

    actual override fun updateWorkingDirectory(path: String) {
        checkOpen()
        location.update {
            check(it.revision < Long.MAX_VALUE) { "Working directory revisions exhausted." }
            DraftLocation(it.environmentId, path, it.revision + 1)
        }
    }

    actual override fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        checkOpen()
        val normalized = environmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
        location.update {
            check(it.revision < Long.MAX_VALUE) { "Working directory revisions exhausted." }
            DraftLocation(normalized, path, it.revision + 1)
        }
    }

    actual override suspend fun selectEnvironment(environmentId: String) {
        checkOpen()
        val normalized = environmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
        if (environments.value.any { it.environmentId.value == normalized && it.status == EnvironmentStatus.Revoked }) {
            return
        }
        if (location.value.environmentId == normalized) return
        if (normalized == normalizedInitialEnvironmentId && normalized == BuiltInLocalEnvironmentIdValue) {
            location.update {
                check(it.revision < Long.MAX_VALUE) { "Working directory revisions exhausted." }
                DraftLocation(normalized, initialWorkingDirectory, it.revision + 1)
            }
            return
        }
        var pendingLocation: DraftLocation? = null
        location.update {
            check(it.revision < Long.MAX_VALUE) { "Working directory revisions exhausted." }
            DraftLocation(normalized, "~", it.revision + 1).also { next -> pendingLocation = next }
        }
        val expected = requireNotNull(pendingLocation)
        val launchBase = if (normalized == BuiltInLocalEnvironmentIdValue) initialWorkingDirectory else ""
        val validated = try {
            views.services.global.validateDirectory(
                DirectoryQuery(path = "~", launchBaseDirectory = launchBase, environmentId = normalized),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        if (validated is DirectoryValidationResult.Directory && validated.path.isNotBlank() && '\u0000' !in validated.path) {
            if (!closed && owner.isActive) {
                location.update { current ->
                    if (current != expected) current
                    else {
                        check(current.revision < Long.MAX_VALUE) { "Working directory revisions exhausted." }
                        DraftLocation(normalized, validated.path, current.revision + 1)
                    }
                }
            }
        }
    }

    actual override suspend fun <T> submit(expectedRevision: Long, open: suspend (AgentId) -> T): T? {
        checkOpen()
        // tryLock is admission, not a queue: a duplicate cannot wait and consume a later draft.
        if (!submission.tryLock()) return null
        try {
            currentCoroutineContext().ensureActive()
            checkOpen()
            val captured = composer.state.value
            if (captured.lifecycle != ComposerLifecycle.Open ||
                captured.revision != expectedRevision || captured.text.length == 0
            ) return null
            val capturedLocation = location.value
            val index = views.services.global.createSession(capturedLocation.path, capturedLocation.environmentId)
            checkOpen()
            val persisted = open(index)
            checkOpen()
            val view = views.open(index)
            val binding = view.current()
            binding.submit(listOf(ContentItem.InputText(captured.text)))
            currentCoroutineContext().ensureActive()
            checkOpen()
            composer.clear(captured.revision)
            // Compare revisions as well as paths/environments: A -> B -> A is still a later edit.
            location.compareAndSet(
                capturedLocation,
                DraftLocation(normalizedInitialEnvironmentId, initialWorkingDirectory, capturedLocation.revision),
            )
            return persisted
        } finally {
            submission.unlock()
        }
    }

    actual override fun close() {
        closed = true
        composer.close()
        composerScope.cancel()
    }
}
