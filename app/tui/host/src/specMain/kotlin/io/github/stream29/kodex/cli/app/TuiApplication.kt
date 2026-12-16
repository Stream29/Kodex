package io.github.stream29.kodex.cli.app

import kotlinx.io.files.Path

public enum class TuiSignOutResult { Cleared, AlreadyAbsent, Replaced }

/**
 * Presents the frontend Application and its notifications in a terminal.
 * The caller owns the Application, including its subscriptions and shutdown.
 */
public expect suspend fun runTuiApplication(
    application: KodexApplication,
    localSignInNotice: String? = null,
    signOut: (suspend () -> TuiSignOutResult)? = null,
): TuiSignOutResult?

/** Native diagnostics with an injected process-liveness probe; never initializes backend logging. */
public expect suspend fun initializeTuiLogging(home: Path, processAlive: (Long) -> Boolean): Unit
