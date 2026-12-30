package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AuthSession

/** Binds global routes to a borrowed HTTP client without a subject. Shared settings, notification hooks and account email require the session overload. */
public expect fun httpGlobalBusiness(client: BusinessHttpClient): GlobalBusiness

/** Pins shared settings, notification hooks and account email calls and collections to the validated session's backend, user and tenant. */
public expect fun httpGlobalBusiness(client: BusinessHttpClient, session: AuthSession): GlobalBusiness
