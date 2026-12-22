package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient

/**
 * Runs [block] with an exclusively owned [HttpClient] that manages its own engine
 * (`manageEngine = true` with no active `config {}` shared views), then closes the client and
 * awaits its client and engine jobs within a single bounded `NonCancellable` cleanup timeout.
 *
 * Do not call this on borrowed clients, `HttpClient(engine)` wrappers, or `config {}` views,
 * because joining a shared `engineJob` can deadlock.
 *
 * If cleanup exceeds the timeout, both the client and its engine job are cancelled to keep
 * shutdown bounded; cancellation on timeout does not guarantee engine cleanup has finished
 * draining, and the timeout alone does not override a completed [block] result. If `close()`
 * throws, the failure is thrown when [block] completed normally or attached via `addSuppressed`
 * when [block] failed or was cancelled.
 */
public expect suspend fun <R> HttpClient.useOwned(block: suspend (HttpClient) -> R): R
