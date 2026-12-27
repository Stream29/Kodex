package io.github.stream29.kodex.identity

import kotlinx.coroutines.asContextElement
import kotlin.coroutines.CoroutineContext

private val boundUser = ThreadLocal<UserContext?>()

/** A null value means no original caller was captured, so execution still uses [currentUser]. */
private val boundOriginalCaller = ThreadLocal<UserContext?>()

public actual fun currentUserOrNull(): UserContext? = boundUser.get()

public actual fun userContextElement(user: UserContext): CoroutineContext = boundUser.asContextElement(user)

public actual fun originalAgentCaller(): UserContext = boundOriginalCaller.get() ?: currentUser()

public actual fun originalAgentCallerElement(caller: UserContext): CoroutineContext =
    boundOriginalCaller.asContextElement(boundOriginalCaller.get() ?: caller)
