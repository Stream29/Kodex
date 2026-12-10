package io.github.stream29.kodex.agentstate.contract

/**
 * Normal result of one [AgentLlmProvider.requestLlm] call, after provider-owned retries.
 */
public enum class RequestFinish {
    /** The server completed this request and ended the logical turn. */
    Finish,

    /** Sampling can continue after a safe point, including after steer preemption. */
    Continue,

}
