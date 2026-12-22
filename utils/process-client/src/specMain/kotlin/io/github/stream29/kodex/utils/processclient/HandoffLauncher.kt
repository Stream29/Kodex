package io.github.stream29.kodex.utils.processclient

/**
 * Executes [command] directly once and returns the root launcher process exit code.
 *
 * Reuses [ProcessCommand] validation, `argv`, `workingDirectory`, and `environment` override
 * semantics without inserting a shell (JDK Unix retains its own `ENOEXEC` handling). Caller
 * cancellation is checked on entry and before launch.
 *
 * Standard input receives EOF and standard output/error are discarded rather than attached to
 * caller pipes, so descendants that inherit standard streams cannot pin caller pipes. Commands
 * that need background output must redirect it themselves.
 *
 * This operation owns only the launcher root and local resources. It does not perform
 * process-tree cleanup, does not guarantee escaping an outer Job, container, or login session,
 * and does not retry with another mechanism if the OS refuses launch. Once the launcher can
 * run, it may already have dispatched its target. On cancellation or observation failure before
 * a normal exit is observed, only the still-owned launcher root is stopped, confirmed exited,
 * and released; if the command `exec`s in place it remains the same root. There is no built-in
 * timeout. Entering a system call does not guarantee withdrawal or immediate cancellation, and
 * hard interrupts do not guarantee cleanup execution.
 *
 * Once a normal exit code is observed internally it is retained, though caller cancellation on
 * return can still prevent receipt (do not replay blindly). Cleanup failure alone does not alter
 * an observed exit code; this layer emits one best-effort short stderr diagnostic containing
 * only stage and error type or OS code, never the command, URL, path, raw error text, or output.
 * When a primary failure or cancellation is thrown, distinct cleanup failures are suppressed on
 * it and unconfirmed release attaches [ProcessRollbackUnconfirmed].
 *
 * @throws ProcessException when launcher startup or exit observation fails.
 * @throws kotlinx.coroutines.CancellationException when the caller is cancelled.
 */
public expect suspend fun runHandoffLauncher(command: ProcessCommand): Int
