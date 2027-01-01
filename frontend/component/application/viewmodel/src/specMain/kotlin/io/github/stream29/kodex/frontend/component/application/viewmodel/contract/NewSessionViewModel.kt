package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import io.github.stream29.kodex.frontend.component.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.defaultAgentEnvironmentIdState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.defaultSessionCatalogEnvironmentsState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.daemonRegistrationCommand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val emptyNewSessionLocalOverridesState: StateFlow<NewSessionLocalOverrides?> = MutableStateFlow(null)
private val idleNewSessionSubmission: StateFlow<Boolean> = MutableStateFlow(false)

/** Persisted local provider override for the New Session draft; `null` continues following shared defaults. */
public sealed interface DraftProviderOverride {
    /** Explicitly chosen complete [LlmConfig], even when equal to the current shared default. */
    public data class Selected(public val configuration: LlmConfig) : DraftProviderOverride
    /**
     * Explicit local placeholder for a missing, unresolvable, or environment-invalidated override.
     * Keeps the workspace location and prevents silently falling back to shared defaults.
     */
    public data object PendingReselection : DraftProviderOverride
}

/** Explicit client-local workspace override mode; `null` continues following shared defaults. */
public sealed interface DraftLocationOverride {
    /**
     * User edited only the directory path without explicitly choosing an environment.
     * Keeps [cwd] independent of default path updates (even when equal to the current default)
     * without borrowing [cwd.path] onto a different environment.
     */
    public data class PathOnly(public val cwd: AgentCwd) : DraftLocationOverride {
        init {
            require('\u0000' !in cwd.environmentId && '\u0000' !in cwd.path) {
                "cwd must not contain NUL."
            }
        }
    }

    /**
     * User explicitly selected or confirmed [environmentId] (optionally with an explicit [path]).
     * Keeps the workspace independent of defaults even when equal to the current default;
     * a `null` [path] stays on [environmentId]'s own home/default directory without borrowing
     * another environment's path.
     */
    public data class Environment(
        public val environmentId: String,
        public val path: String? = null,
    ) : DraftLocationOverride {
        init {
            require(environmentId.isNotBlank() && '\u0000' !in environmentId) {
                "environmentId must be non-blank and must not contain NUL."
            }
            require(path == null || (path.isNotBlank() && '\u0000' !in path)) {
                "path must be non-blank and must not contain NUL when present."
            }
        }
    }
}

/**
 * Explicit client-local override delta for the New Session draft.
 *
 * Only explicit user overrides are represented here; `null` fields continue inheriting live cloud
 * shared defaults. Pending first-submission state is never included.
 */
public data class NewSessionLocalOverrides(
    public val locationOverride: DraftLocationOverride? = null,
    public val providerOverride: DraftProviderOverride? = null,
) {
    public val isEmpty: Boolean
        get() = locationOverride == null && providerOverride == null
}

/** Editable creation inputs, not a committed Agent settings snapshot. */
public data class NewSessionDraftSettings(
    public val cwd: AgentCwd?,
    public val providerSelection: DraftProviderSelection,
) {
    public val providerConfig: LlmConfig?
        get() = when (val selection = providerSelection) {
            is DraftProviderSelection.Following -> selection.configuration
            is DraftProviderSelection.FollowingLegacy -> selection.configuration
            is DraftProviderSelection.Selected -> selection.configuration
            is DraftProviderSelection.Unavailable, DraftProviderSelection.Unselected -> null
        }
}

/** Frontend-only detail explaining why a draft provider selection cannot be used. */
public sealed interface DraftProviderConflict {
    /** Selected ACP client belongs to [clientEnvironmentId], which differs from [workspaceEnvironmentId]. */
    public data class AcpEnvironmentMismatch(
        public val clientConfigId: String,
        public val clientName: String?,
        public val clientEnvironmentId: String,
        public val workspaceEnvironmentId: String,
    ) : DraftProviderConflict
}

/** Frontend only; distinguishes following defaults from explicit selection, unset, and unavailable states. */
public sealed interface DraftProviderSelection {
    /** Resolved shared default followed because no local provider override is set. */
    public data class Following(public val configuration: LlmConfig) : DraftProviderSelection
    /**
     * Legacy shared default followed because no local provider override is set.
     * Carries the original [reference] and same-frame [admission] result; only [LlmAdmission.Ready]
     * yields a complete [LlmConfig.Responses]. Never disguised as fixed legacy history.
     */
    public data class FollowingLegacy(
        public val reference: LegacyRunnerRef,
        public val admission: LlmAdmission<LlmConfig.Responses>,
    ) : DraftProviderSelection {
        /** @return Resolved configuration when [admission] is [LlmAdmission.Ready]; `null` otherwise. */
        public val configuration: LlmConfig.Responses?
            get() = (admission as? LlmAdmission.Ready)?.config
    }
    /** Explicitly selected whole value (distinct from [Following] even when [configuration] is equal). */
    public data class Selected(public val configuration: LlmConfig) : DraftProviderSelection
    /** Local override or shared default exists but is missing, unresolvable, or incompatible with this workspace. */
    public data class Unavailable(
        public val reason: ExecutionUnavailableReason? = null,
        public val conflict: DraftProviderConflict? = null,
    ) : DraftProviderSelection
    /** No local provider override and no configured shared default. */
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
    /** True from application admission until the New Session command completes, even if its caller unmounts. */
    public val submitting: StateFlow<Boolean>
        get() = idleNewSessionSubmission
    /** True while an in-memory retry target for a previously created root awaits first-turn admission. */
    public val hasPendingFirstSubmit: Boolean
        get() = false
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

    /** Drop the retry target for a closed root without discarding the text. */
    public fun detachFirstSubmit(rootAgentId: AgentId): Unit = Unit

    /**
     * Latest explicit local override delta for host-local persistence, or `null` until the user
     * explicitly edits workspace location or overrides the provider. Never emits for cloud default
     * updates, automatic home resolution on an unedited workspace, or [restoreLocalOverrides].
     */
    public val localOverrides: StateFlow<NewSessionLocalOverrides?>
        get() = emptyNewSessionLocalOverridesState

    /**
     * Applies host-local restored overrides without freezing unspecified fields against cloud
     * defaults. When [onlyIfUntouched] is `true`, ignores late restoration after the user has
     * explicitly edited the workspace location or provider override.
     */
    public fun restoreLocalOverrides(
        overrides: NewSessionLocalOverrides,
        onlyIfUntouched: Boolean = false,
    ): Unit = Unit

    /**
     * Creates or reuses the pending root and submits the trimmed text. Blank, stale and duplicate
     * attempts return null. The returned tab may still be loading. Only matching admission (202)
     * consumes the captured revision; execution failures arrive via the live TurnErrors stream.
     * Built-in creation resets an unedited directory; ACP keeps the selected workspace.
     *
     * Call from a surviving frontend command owner. Failures propagate without automatic replay.
     * An unknown creation does not prove the root is absent. Once known, the root remains the
     * retry target until admission, a workspace/provider change or [detachFirstSubmit].
     */
    public suspend fun submit(expectedRevision: Long): AgentTabViewModel?

    /** Opens the created tab and installs its live observations before admitting the first Turn. */
    public suspend fun submit(
        expectedRevision: Long,
        open: suspend (AgentId) -> AgentTabViewModel,
    ): AgentTabViewModel? = submit(expectedRevision)
}

/** Optional initial path, preferred daemon, public onboarding endpoint, and submission lock state. */
public data class NewSessionViewModelArguments(
    public val initialWorkingDirectory: String = "",
    public val initialEnvironmentId: String = "",
    public val backendUrl: String? = null,
    public val submitting: StateFlow<Boolean> = idleNewSessionSubmission,
)

/** Creates stable Composer/configuration children without allocating backend storage. */
public fun interface NewSessionViewModelFactory {
    public fun create(arguments: NewSessionViewModelArguments): NewSessionViewModel
}
