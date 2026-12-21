package io.github.stream29.kodex.agentstate.contract

/**
 * Normal result of one [AgentLlmProvider.requestLlm] call, after provider-owned retries.
 */
public enum class RequestFinish {
    /** The server completed this request and ended the logical turn. */
    Finish,

    /** Sampling was attempted and either cooperatively cancelled or requires continuation. */
    Continue,

    /** The provider returned without attempting sampling because there is nothing to sample. */
    Skipped,

    /**
     * Sampling was not attempted because a preempting control arrived or the frozen main-track
     * frontier drifted before dispatch; continuation obligations stay intact so the runtime can
     * re-read at the next safepoint under its bounded no-progress guard.
     */
    Deferred,

    /**
     * Sampling was not attempted because the provider waited for external availability
     * (such as a remote environment reconnecting or a control version advancing while offline)
     * and is yielding back to the safepoint to re-read configuration, controls, and frontier
     * without counting against the no-progress spin guard.
     */
    YieldedAfterWait,
}
