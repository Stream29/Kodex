package io.github.stream29.kodex.identity

import kotlin.coroutines.CoroutineContext

/** The authenticated caller or active Turn owner. Unbound jobs have no implicit authority. */
public expect fun currentUserOrNull(): UserContext?

public fun currentUser(): UserContext = checkNotNull(currentUserOrNull()) { "No user is bound to this operation." }

/** Binds a server-verified principal for the lifetime of a coroutine. Only supported on the JVM. */
public expect fun userContextElement(user: UserContext): CoroutineContext
