package io.github.stream29.kodex.scheduler.inmemory

import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import kotlin.time.Duration
import kotlin.time.Instant

/** A process-local store on a manually controlled clock. Each instance has an independent ticket domain. */
public interface InMemoryScheduler {
    /** Changes virtual time, including backwards to model a wall-clock rollback. */
    public fun setTime(now: Instant)

    /** Advances virtual time by a finite, positive duration. */
    public fun advanceBy(duration: Duration): Instant

    /** Serializes this block against other writes; thrown failures discard all its job mutations. */
    public fun <R> withJobs(block: JobScheduler.() -> R): R

    /** The same transaction boundary as [withJobs], with access to dead-letter mutations. */
    public fun <R> withJobAdministration(block: JobAdministration.() -> R): R

    public fun <R> withDeadLetters(block: JobDeadLetters.() -> R): R

    /** Multiple engines can share the same store and compete for its jobs. */
    public fun engine(options: EngineOptions, configure: InMemoryHandlers.() -> Unit): SchedulerEngine
}

public interface InMemoryHandlers {
    public fun <P : Any> bind(def: JobDefinition<P>, prepare: suspend (Firing<P>) -> InMemoryEffect)
}

/** Job mutations in an effect commit with its firing. External side effects cannot be rolled back. */
public fun interface InMemoryEffect {
    public fun JobScheduler.commit(now: Instant)
}

/** Creates an empty scheduler. Virtual time moves only via the returned store. */
public expect fun inMemoryScheduler(initialTime: Instant): InMemoryScheduler
