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
}
