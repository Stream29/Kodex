package io.github.stream29.kodex.rpc.client.http

/** Adapts the borrowed HTTP client to the FHP-06 OAuth attempt endpoints. */
public expect fun httpOAuthAttemptBusiness(client: BusinessHttpClient): OAuthAttemptBusiness
