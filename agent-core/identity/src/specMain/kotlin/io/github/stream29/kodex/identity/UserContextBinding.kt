package io.github.stream29.kodex.identity

import kotlin.coroutines.CoroutineContext

/** @return The authenticated caller or active Turn owner, or null for an unbound job. */
public expect fun currentUserOrNull(): UserContext?

/** @throws IllegalStateException if no user is bound. */
public fun currentUser(): UserContext = checkNotNull(currentUserOrNull()) { "No user is bound to this operation." }

/** Binds a server-verified principal for the lifetime of a coroutine. Only supported on the JVM. */
public expect fun userContextElement(user: UserContext): CoroutineContext

/**
 * Returns the caller bound before switching to an owner's execution context, otherwise [currentUser].
 * @throws IllegalStateException if neither principal is bound.
 */
public expect fun originalAgentCaller(): UserContext

/**
 * Captures the already bound original caller or, on first entry, the verified [caller].
 * Bind before switching owners. This element is independent of [userContextElement].
 * @throws UnsupportedOperationException on non-JVM hosts.
 */
public expect fun originalAgentCallerElement(caller: UserContext): CoroutineContext
