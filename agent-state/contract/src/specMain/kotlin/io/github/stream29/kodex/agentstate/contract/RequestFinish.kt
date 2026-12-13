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

    /** A preempting control arrived before sampling was attempted; obligations stay intact. */
    Deferred,
}
