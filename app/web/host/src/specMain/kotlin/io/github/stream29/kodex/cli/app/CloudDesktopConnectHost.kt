package io.github.stream29.kodex.cli.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.io.Source

/** The configured credential was rejected at startup; transport and protocol failures are distinct. */
public class DesktopFrontendAuthenticationRequiredException internal constructor(message: String) :
    IllegalStateException(message)

/** Public approval details and the native-only operation that waits for the resulting credential. */
public class DesktopBrowserApproval(
    public val userCode: String,
    public val verificationUri: String,
    public val awaitToken: suspend () -> String,
)

/** Authentication and local persistence are supplied by the CLI; the host owns the browser boundary. */
public class DesktopConnectLogin(
    public val withPassword: suspend (backendUrl: String, username: String, password: String) -> String,
    public val requestApproval: suspend (backendUrl: String) -> DesktopBrowserApproval,
    public val save: suspend (backendUrl: String, token: String) -> Unit,
    public val openApprovalBrowser: (suspend (verificationUri: String) -> Unit)? = null,
)

/**
 * Opens a private Connect & Sign-In page. After upstream preflight and [DesktopConnectLogin.save]
 * succeed, it moves the same browser document to the authenticated relay on the same origin.
 */
public expect suspend fun <R> withCloudDesktopConnectHost(
    defaultBackendUrl: String?,
    login: DesktopConnectLogin,
    openResource: (String) -> Source?,
    newSecret: () -> String,
    block: suspend CoroutineScope.(privateLaunchUrl: String) -> R,
): R
