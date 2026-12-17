package io.github.stream29.kodex.agentruntime.contract

/** Execution for one Agent. Distributed observation and admission are owned by TurnStore. */
public interface AgentRuntime {
    /**
     * Acquires the execution lease and establishes the durable Turn fence before draining work.
     * Calls [onLeaseAcquired] only when this invocation owns the work and can take over wakeup
     * consumption. A wakeup is not itself an implicit Resume.
     */
    public suspend fun drainControls(onLeaseAcquired: () -> Unit = {})
}
