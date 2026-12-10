package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.daemonRegistrationCommand
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTargetOption
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.coroutines.flow.StateFlow

/** Editable creation inputs, not a committed Agent settings snapshot. */
public data class NewSessionDraftSettings(
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderSelection,
    public val requestUserInputMode: RequestUserInputMode = RequestUserInputMode.AskUser,
)

/** Paired location from one committed New Session draft revision. */
public data class NewSessionWorkspace(
    public val selectedTarget: WorkspaceTarget,
    public val directory: String,
) {
    public constructor(environmentId: String, directory: String) : this(WorkspaceTarget.BuiltIn(environmentId), directory)
    public val environmentId: String get() = selectedTarget.environmentId
}

public data class AcpNewSessionConfiguration(
    public val target: WorkspaceTarget.AcpClient,
    public val configOptions: List<AcpConfigOption> = emptyList(),
    public val configOverrides: Map<String, String> = emptyMap(),
    public val defaults: Map<String, String> = emptyMap(),
    public val probingOptions: Boolean = false,
    public val probeError: String? = null,
    public val online: Boolean = false,
) {
    public fun effectiveValue(option: AcpConfigOption): String =
        configOverrides[option.id] ?: defaults[option.id] ?: option.currentValue
}

/**
 * Application-owned, reusable New Session surface, independent of persisted tabs.
 *
 * Only Composer, selected execution environment, and working directory are local drafts. The four
 * model configuration fields read and edit the shared backend New Session defaults; settings is
 * their read-only projection with the local directory. Selecting another surface or unmounting the
 * renderer closes nothing. The Application closes this child at shutdown, without closing borrowed
 * global/session services.
 */
public interface NewSessionViewModel : ExecutionSettingsEditor, AutoCloseable {
    public val settings: StateFlow<NewSessionDraftSettings>
    public val composer: ComposerViewModel
    /** Stable configuration child, owned by this singleton rather than its renderer. */
    public val runtimeConfiguration: RuntimeConfigurationViewModel
    /** Currently selected daemon identifier, or empty when none is available. */
    public val environmentId: StateFlow<String>
        get() = defaultAgentEnvironmentIdState()
    public val workspace: StateFlow<NewSessionWorkspace>?
        get() = null
    public val workspaceTargets: StateFlow<List<WorkspaceTargetOption>>
    /** Whether this frontend can manage registered ACP profiles, even when none exist yet. */
    public val supportsAcp: Boolean get() = false
    public val acpConfiguration: StateFlow<AcpNewSessionConfiguration?>
    public fun refreshWorkspaceTargets()
    public fun setAcpConfigOverride(target: WorkspaceTarget.AcpClient, configId: String, value: String?)

    /** Commits one pair. Null directory selects the current path on the same daemon or its default on a different daemon. */
    public suspend fun selectWorkspace(target: WorkspaceTarget, directory: String?)
    /** Live inventory of execution environments from the connected Backend. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>
        get() = defaultSessionCatalogEnvironmentsState()
    public val daemonRegistrationCommand: String
        get() = daemonRegistrationCommand(null)

    /**
     * Switches the draft's selected execution environment to [environmentId] and resolves that
     * environment's home/default directory when changing away from the previous environment.
     */
    public suspend fun selectEnvironment(environmentId: String): Unit = Unit

    /**
     * Atomically updates both [environmentId] and [workingDirectory] for this draft without
     * overwriting [workingDirectory] with the target environment's home directory.
     */
    public suspend fun updateEnvironmentAndDirectory(environmentId: String, workingDirectory: String): Unit {
        updateWorkingDirectory(workingDirectory)
    }

    /**
     * Admits the exact Composer revision, creates/opens a Session, appends the unmodified text
     * and admits its resume. Empty (length zero), stale and in-flight duplicate calls return null
     * without queueing another creation. Nonzero whitespace is valid input.
     *
     * Success clears only the consumed revision. Built-in creation resets an unedited directory
     * to the selected daemon's default; ACP creation keeps the selected workspace. Later edits are
     * never consumed by an old callback. Failure propagates, without replay, compensation,
     * deletion or forced navigation.
     *
     * The host must call this from its surviving frontend command owner, not a renderer Job.
     * Cancelling a renderer's wait must not cancel that accepted command or lose its error outlet.
     * The host adds/selects the returned persisted handle; this operation does not navigate.
     *
     * @throws IllegalStateException if this child is closed, the created binding expires before
     * resume admission, or the consumed Composer cannot advance its revision.
     * @throws kotlinx.coroutines.CancellationException if the command owner is cancelled.
     * @throws Exception if creation, opening, initial append or synchronous resume admission fails.
     * An exception does not establish whether an entity or message was already persisted.
     */
    public suspend fun submit(expectedRevision: Long): PersistedSessionViewModel?
}

/** Optional initial path and preferred daemon, plus the public endpoint used for onboarding. */
public data class NewSessionViewModelArguments(
    public val initialWorkingDirectory: String = "",
    public val initialEnvironmentId: String = "",
    public val backendUrl: String? = null,
)

/** Creates stable Composer/configuration children without allocating backend storage. */
public fun interface NewSessionViewModelFactory {
    public fun create(arguments: NewSessionViewModelArguments): NewSessionViewModel
}
