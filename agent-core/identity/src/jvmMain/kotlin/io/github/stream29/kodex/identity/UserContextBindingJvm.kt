package io.github.stream29.kodex.identity

import kotlinx.coroutines.asContextElement
import kotlin.coroutines.CoroutineContext

private val boundUser = ThreadLocal<UserContext?>()

public actual fun currentUserOrNull(): UserContext? = boundUser.get()

public actual fun userContextElement(user: UserContext): CoroutineContext = boundUser.asContextElement(user)
