package io.github.stream29.kodex.identity

import kotlin.coroutines.CoroutineContext

public actual fun currentUserOrNull(): UserContext? = null

public actual fun userContextElement(user: UserContext): CoroutineContext =
    throw UnsupportedOperationException("User binding requires a JVM host.")

public actual fun originalAgentCaller(): UserContext = currentUser()

public actual fun originalAgentCallerElement(caller: UserContext): CoroutineContext =
    throw UnsupportedOperationException("User binding requires a JVM host.")
