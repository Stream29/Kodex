package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.daemonRegistrationCommand
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.coroutines.flow.StateFlow

/** Editable creation inputs, not a committed Agent settings snapshot. */
public data class NewSessionDraftSettings(
    public val cwd: AgentCwd?,
    public val providerSelection: DraftProviderSelection,
    public val requestUserInputMode: RequestUserInputMode = RequestUserInputMode.AskUser,
) {
    public val providerConfig: AgentProviderSelection?
        get() = (providerSelection as? DraftProviderSelection.Selected)?.configuration
}

/** Frontend only; only a selected provider can be used to create a Session. */
public sealed interface DraftProviderSelection {
    public data class Selected(public val configuration: AgentProviderSelection) : DraftProviderSelection
    public data object Unselected : DraftProviderSelection
}

public const val SelectProviderToSend: String = "Select a provider to send."

/**
 * Application-owned, reusable New Session surface, independent of persisted tabs.
 *
 * The Composer and working location are local drafts. An explicit provider choice also belongs
 * to the draft; until then it follows applicable defaults. Unmounting the renderer closes nothing.
 */
public interface NewSessionViewModel : ExecutionSettingsEditor, AutoCloseable {
    public val settings: StateFlow<NewSessionDraftSettings>
    public val composer: ComposerViewModel
    /** Stable configuration child, owned by this singleton rather than its renderer. */
    public val runtimeConfiguration: RuntimeConfigurationViewModel
    /** Currently selected daemon identifier, or empty when none is available. */
    public val environmentId: StateFlow<String>
        get() = defaultAgentEnvironmentIdState()
    /** Why sending is currently unavailable, or null when the draft can be sent. */
    public val submissionBlock: StateFlow<String?>
    public fun refreshAcpClients(): Unit = Unit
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
     * Creation uses a deterministic entity receipt. Resume returns after admission (202), not execution;
     * later rejection is reported by the Session's live TurnErrors stream.
     * Admission clears only the consumed revision. Built-in creation resets an unedited directory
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

    /** Opens the created tab and installs its live observations before admitting the first Turn. */
    public suspend fun submit(
        expectedRevision: Long,
        open: suspend (AgentId) -> PersistedSessionViewModel,
    ): PersistedSessionViewModel? = submit(expectedRevision)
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
