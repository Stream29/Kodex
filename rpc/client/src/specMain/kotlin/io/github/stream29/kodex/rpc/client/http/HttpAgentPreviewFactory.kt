package io.github.stream29.kodex.rpc.client.http

/** Real HTTP preview adapter backed by `A12`–`A14` with applied UTF-8 byte recovery. */
public expect fun httpAgentPreview(client: BusinessHttpClient): HttpAgentPreview
