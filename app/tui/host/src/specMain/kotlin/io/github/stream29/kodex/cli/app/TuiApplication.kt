package io.github.stream29.kodex.cli.app

import kotlinx.io.files.Path

public enum class TuiSignOutResult { Cleared, AlreadyAbsent, Replaced }

/**
 * Presents the frontend Application and its notifications in a terminal.
 * The caller owns the Application, including its subscriptions and shutdown.
 *
 * Once all child jobs finish, this invocation attempts to clear the title exactly
 * once if any agent-count title write returned normally. A failed first write
 * is not retried and does not trigger cleanup on its own.
 *
 * A cleanup failure propagates unless the scope already failed or was cancelled.
 * In that case the scope exception remains primary and a distinct cleanup
 * exception is suppressed.
 */
public expect suspend fun runTuiApplication(
    application: KodexApplication,
    localSignInNotice: String? = null,
    signOut: (suspend () -> TuiSignOutResult)? = null,
): TuiSignOutResult?

/** Native diagnostics with an injected process-liveness probe; never initializes backend logging. */
public expect suspend fun initializeTuiLogging(home: Path, processAlive: (Long) -> Boolean): Unit
