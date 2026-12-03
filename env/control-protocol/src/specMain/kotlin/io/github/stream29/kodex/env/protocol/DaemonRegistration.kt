package io.github.stream29.kodex.env.protocol

/** Operator-facing setup command; never includes a device credential. */
public expect fun daemonRegistrationCommand(backendUrl: String?): String
