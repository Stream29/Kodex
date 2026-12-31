package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AuthSession
import io.github.stream29.kodex.rpc.models.CurrentSubjectReceipt

/** Binds global routes to a borrowed HTTP client without a subject. Shared settings, notification hooks and account email require a subject-bound overload. */
public expect fun httpGlobalBusiness(client: BusinessHttpClient): GlobalBusiness

/** Pins shared settings, notification hooks and account email calls and collections to the validated session's backend, user and tenant. */
public expect fun httpGlobalBusiness(client: BusinessHttpClient, session: AuthSession): GlobalBusiness

/**
 * Pins subject-guarded global routes to a [CurrentSubjectReceipt] obtained via
 * [GlobalBusiness.currentSubject] when an [AuthSession] binding is unavailable (e.g. AgentCli
 * before settings access). Keep the binding strictly in memory for the current client context and
 * never log it.
 */
public expect fun httpGlobalBusiness(client: BusinessHttpClient, subject: CurrentSubjectReceipt): GlobalBusiness
