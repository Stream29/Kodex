package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

/**
 * Joint execution target pairing a runner kind with its exact host environment.
 *
 * Guarantees `host(BuiltIn(e)) = e` and `host(AcpClient(c, e)) = c.environmentId`,
 * preventing illegal cross-host `(target, cwd)` combinations by construction.
 */
public sealed interface ExecutionTarget {
    public val environmentId: String
    public val runnerKind: SessionRunnerKind

    /** Built-in Responses execution hosted on [environmentId]. */
    public data class BuiltIn(
        override val environmentId: String,
    ) : ExecutionTarget {
        override val runnerKind: SessionRunnerKind get() = SessionRunnerKind.Responses
    }

    /** External ACP client profile hosted on [environmentId]. */
    public data class AcpClient(
        public val clientConfigId: String,
        override val environmentId: String,
    ) : ExecutionTarget {
        override val runnerKind: SessionRunnerKind get() = SessionRunnerKind.Acp
    }
}

/** Selectable target entry in the joint Target + Environment + Working Directory selector. */
public data class ExecutionTargetOption(
    public val target: ExecutionTarget,
    public val label: String,
    public val environmentLabel: String,
    public val online: Boolean,
    public val clientConfig: AcpClientConfig? = null,
) {
    public val environmentId: String get() = target.environmentId
    public val runnerKind: SessionRunnerKind get() = target.runnerKind
}

/** Atomic `(environmentId, cwd, runner)` commit payload for New Session and `reconfigureAgentExecution`. */
public data class ExecutionTargetSelection(
    public val environmentId: String,
    public val cwd: String,
    public val runner: AgentRunnerSettings,
) {
    init {
        require(environmentId.isNotBlank()) { "environmentId must not be blank." }
        require(cwd.isNotBlank()) { "cwd must not be blank." }
        if (runner is AgentRunnerSettings.Acp) {
            require(runner.clientConfigId.isNotBlank()) { "ACP clientConfigId must not be blank." }
        }
    }
}

/**
 * Uncommitted draft state for the joint Target + Environment + Working Directory selector.
 * Switching [selectedTarget] to a different host resets [cwd] before the pair can be committed.
 */
public data class ExecutionTargetPickerState(
    public val targets: List<ExecutionTargetOption> = emptyList(),
    public val selectedTarget: ExecutionTarget,
    public val cwd: String,
    public val submitting: Boolean = false,
    public val error: String? = null,
    public val closed: Boolean = false,
) {
    public val environmentId: String get() = selectedTarget.environmentId
    public val selectedOption: ExecutionTargetOption?
        get() = targets.firstOrNull { it.target == selectedTarget }
}

/**
 * Host-owned ports for the joint Target + Environment + Working Directory picker used on
 * both New Session and Active Session (`reconfigureAgentExecution`).
 */
public interface ExecutionTargetPickerDependencies {
    public val targets: StateFlow<List<ExecutionTargetOption>>
    public val initialTarget: ExecutionTarget
    public val initialCwd: String

    /** Returns the suggested directory when switching to a target on another host environment. */
    public fun defaultCwdFor(target: ExecutionTarget): String

    /** Builds the target [AgentRunnerSettings] for [target] (preserving compatible runner fields). */
    public fun resolveRunnerFor(target: ExecutionTarget): AgentRunnerSettings

    /**
     * Validates and commits `(environmentId, cwd, runner)` atomically.
     * Returns `true` when committed, `false` when cleanly rejected (e.g. stale target).
     */
    public suspend fun commit(selection: ExecutionTargetSelection): Boolean
}

/**
 * Stateful ViewModel for the joint Target + Environment + Working Directory picker.
 * Owns only the uncommitted draft until [submit] atomically commits `(environmentId, cwd, runner)`.
 */
public interface ExecutionTargetPickerViewModel : AutoCloseable {
    public val state: StateFlow<ExecutionTargetPickerState>

    /** Switches the uncommitted target; resets [ExecutionTargetPickerState.cwd] when the host changes. */
    public fun selectTarget(target: ExecutionTarget): Unit

    /** Updates the uncommitted working directory draft text. */
    public fun updateCwd(cwd: String): Unit

    /**
     * Validates and commits `(selectedTarget.environmentId, cwd, resolveRunnerFor(selectedTarget))` atomically.
     * Rejects blank paths, offline targets, or mismatched target/runner pairs before invoking commit.
     */
    public suspend fun submit(cwdOverride: String? = null): Boolean

    public override fun close(): Unit
}

/** Projects canonical [ExecutionTargetOption] rows from environments and ACP client profiles. */
public expect fun buildExecutionTargetOptions(
    environments: List<EnvironmentDescriptor>,
    acpClients: List<AcpClientConfig>,
): List<ExecutionTargetOption>
