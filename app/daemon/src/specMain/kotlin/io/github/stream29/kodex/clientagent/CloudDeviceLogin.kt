package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.identity.ResourceScope
import kotlin.time.TimeMark

/** The two durable on-device credentials issued by the cloud login facade. */
public enum class CloudDeviceLoginRole { Frontend, Agent }

public data class CloudDeviceLoginTarget(
    public val role: CloudDeviceLoginRole,
    public val label: String,
    public val environmentId: String? = null,
    public val hostname: String? = null,
    public val scope: ResourceScope? = null,
)

/** Safe display values and a private, backend-bound polling capability. Do not persist the challenge. */
public class CloudDeviceLoginChallenge internal constructor(
    public val userCode: String,
    public val verificationUri: String,
    internal val backendUrl: String,
    internal val protocolVersion: String,
    internal val target: CloudDeviceLoginTarget,
    internal val pollingCode: String,
    internal val pollIntervalSeconds: Int,
    internal val started: TimeMark,
)

/** Starts a short-lived device login. Only [CloudDeviceLoginChallenge.userCode] is shown to the operator. */
public expect suspend fun requestCloudDeviceLogin(
    backendUrl: String,
    target: CloudDeviceLoginTarget,
    protocolVersion: String,
    allowInsecureLoopback: Boolean = false,
): CloudDeviceLoginChallenge

/** Waits for approval respecting the backend's polling cadence; returns the device token once. */
public expect suspend fun awaitCloudDeviceLogin(challenge: CloudDeviceLoginChallenge): String

/** Exchanges a username or email login and password for a token of the requested role and environment. */
public expect suspend fun loginCloudDeviceWithPassword(
    backendUrl: String,
    login: String,
    password: String,
    target: CloudDeviceLoginTarget,
    protocolVersion: String,
    allowInsecureLoopback: Boolean = false,
): String
