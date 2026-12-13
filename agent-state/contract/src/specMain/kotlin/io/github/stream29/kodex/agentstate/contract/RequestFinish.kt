package io.github.stream29.kodex.agentstate.contract

/**
 * Normal result of one [AgentLlmProvider.requestLlm] call, after provider-owned retries.
 */
public enum class RequestFinish {
    /** The server completed this request and ended the logical turn. */
    Finish,

    /** Sampling can continue after a normal, non-final result. */
    Continue,

    /** The provider returned without starting sampling. */
    Skipped,

    /** A queued Steer or ReconfigureExecution preempted sampling at a safe point. */
    Preempted,

}
