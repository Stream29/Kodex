package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.daemonRegistrationCommand
import kotlinx.coroutines.flow.StateFlow

/** Paired location from one committed New Session draft revision. */
public data class NewSessionWorkspace(
    public val environmentId: String,
    public val directory: String,
)

/**
 * Application-owned, reusable New Session surface, independent of persisted tabs.
 *
 * Only Composer, selected execution environment, and working directory are local drafts. The four
 * model configuration fields read and edit the shared backend New Session defaults; settings is
 * their read-only projection with the local directory. Selecting another surface or unmounting the
 * renderer closes nothing. The Application closes this child at shutdown, without closing borrowed
 * global/session services.
 */
public interface NewSessionViewModel : AgentSettingsViewModel, AutoCloseable {
    public val composer: ComposerViewModel
    /** Stable configuration child, owned by this singleton rather than its renderer. */
    public val runtimeConfiguration: RuntimeConfigurationViewModel
    /** Currently selected daemon identifier, or empty when none is available. */
    public val environmentId: StateFlow<String>
        get() = defaultAgentEnvironmentIdState()
    public val workspace: StateFlow<NewSessionWorkspace>?
        get() = null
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
     * Success clears only the consumed revision and resets an unedited directory to the selected
     * daemon's default. This child remains usable for another creation. Later edits are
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
