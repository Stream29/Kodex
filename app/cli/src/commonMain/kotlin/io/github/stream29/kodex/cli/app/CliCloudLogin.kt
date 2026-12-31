@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_login_is_terminal
import io.github.stream29.kodex.cli.app.logininterop.kodex_password_begin
import io.github.stream29.kodex.cli.app.logininterop.kodex_password_end
import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.awaitCloudDeviceLogin
import io.github.stream29.kodex.clientagent.loginCloudDeviceWithPassword
import io.github.stream29.kodex.clientagent.requestCloudDeviceLogin
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.externalurl.openExternalUrl
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import io.github.stream29.kodex.cli.app.logininterop.kodex_password_file

private val CliLoginInput = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.CliLoginInput")

internal class CliDeviceLoginOptions(
    val password: Boolean,
    val login: String?,
    val filePassword: String?,
) {
    val requestsPassword: Boolean get() = password || filePassword != null || login != null
}

internal class CliLoginTerminal(
    val isInteractive: () -> Boolean = ::cliStdinIsTerminal,
    val prompt: suspend (String) -> String? = { message ->
        withContext(CliLoginInput) {
            printCliMessage(message, true)
            readlnOrNull()
        }
    },
    val readHiddenPassword: suspend () -> String? = ::readCliHiddenPassword,
    val write: (String) -> Unit = { printCliMessage(it, true) },
)

internal fun cliStdinIsTerminal(): Boolean = kodex_login_is_terminal() != 0

internal class CliLoginCancelled : IllegalStateException("Sign-in cancelled.")

internal suspend fun readPasswordFile(path: String): String = withContext(CliLoginInput) {
    require('\u0000' !in path) { "Invalid password file path." }
    val limit = 64 * 1024
    val bytes = ByteArray(limit + 1)
    try {
        val n = bytes.usePinned { kodex_password_file(path, it.addressOf(0), limit) }
        require(n >= 0) {
            when (n) {
                -1 -> "Password file does not exist."
                -2, -3 -> "Use a regular password file, not a pipe, device or process descriptor."
                -5 -> "Password file exceeds 64 KiB."
                else -> "Could not read password file."
            }
        }
        val text = bytes.decodeToString(0, n, throwOnInvalidSequence = true)
        if (text.endsWith("\r\n")) text.dropLast(2) else text.removeSuffix("\n")
    } finally {
        bytes.fill(0)
    }
}

private suspend fun readCliHiddenPassword(): String? = withContext(CliLoginInput) {
    withCliStdinEchoDisabled {
        printCliMessage("Password (input hidden):", true)
        readlnOrNull()
    }
}

internal inline fun <T> withCliStdinEchoDisabled(read: () -> T): T {
    check(kodex_password_begin() != 0) { "Could not disable terminal echo. Use --file instead." }
    var failure: Throwable? = null
    try {
        return read()
    } catch (thrown: Throwable) {
        failure = thrown
        throw thrown
    } finally {
        if (kodex_password_end() == 0) {
            val restoreFailure = IllegalStateException("Could not restore terminal input mode.")
            if (failure != null) failure.addSuppressed(restoreFailure) else throw restoreFailure
        }
    }
}

internal class CliCloudLogin(
    private val terminal: CliLoginTerminal = CliLoginTerminal(),
    private val browserLogin: (suspend (String, CloudDeviceLoginTarget, Boolean) -> String)? = null,
    private val passwordLogin: (suspend (String, String, String, CloudDeviceLoginTarget, Boolean) -> String)? = null,
    private val protocolVersion: String = GeneratedKodexApplicationVersion,
) {
    private suspend fun performBrowserLogin(
        url: String,
        target: CloudDeviceLoginTarget,
        allowInsecure: Boolean,
    ): String {
        browserLogin?.let { return it(url, target, allowInsecure) }
        val challenge = requestCloudDeviceLogin(url, target, protocolVersion, allowInsecure)
        presentCliBrowserApproval(challenge.verificationUri, challenge.userCode, terminal.write)
        return awaitCloudDeviceLogin(challenge)
    }

    private suspend fun performPasswordLogin(
        url: String,
        login: String,
        password: String,
        target: CloudDeviceLoginTarget,
        allowInsecure: Boolean,
    ): String {
        passwordLogin?.let { return it(url, login, password, target, allowInsecure) }
        return loginCloudDeviceWithPassword(url, login, password, target, protocolVersion, allowInsecure)
    }
    suspend fun promptForBackendUrl(options: CliDeviceLoginOptions? = null, defaultUrl: String? = null): String {
        check(options?.filePassword == null && terminal.isInteractive()) {
            "Missing cloud backend URL. Pass --backend-url or set $KodexBackendUrlEnvironmentVariable."
        }
        val question = if (defaultUrl == null) "Cloud backend URL:" else "Cloud backend URL [$defaultUrl] (Enter to keep, q to quit):"
        val answer = terminal.prompt(question)?.trim() ?: throw CliLoginCancelled()
        if (defaultUrl != null && answer.equals("q", ignoreCase = true)) throw CliLoginCancelled()
        return parseCloudBackendUrl(if (defaultUrl != null && answer.isEmpty()) defaultUrl else answer)
    }

    suspend fun login(
        backendUrl: String,
        target: CloudDeviceLoginTarget,
        options: CliDeviceLoginOptions? = null,
        allowInsecureLoopback: Boolean = false,
    ): String {
        validateBackendEndpoint(backendUrl, allowInsecureLoopback)
        val password = options?.requestsPassword == true || choosePassword()
        if (!password) return performBrowserLogin(backendUrl, target, allowInsecureLoopback)
        val fromFile = options?.filePassword
        if (fromFile == null) {
            check(terminal.isInteractive()) { "Hidden password input requires a terminal. Use --file or browser sign-in." }
        }
        val rawLogin = options?.login ?: terminal.prompt("Username or email:") ?: throw CliLoginCancelled()
        val parsedLogin = parseLoginIdentity(rawLogin)
            ?: throw IllegalArgumentException("Enter a valid username or email address.")
        val secret = fromFile ?: terminal.readHiddenPassword() ?: throw CliLoginCancelled()
        require(secret.isNotEmpty()) { "Sign-in requires a password." }
        return try {
            performPasswordLogin(backendUrl, parsedLogin.value, secret, target, allowInsecureLoopback)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (upgrade: BackendPreflightProtocolMismatch) {
            throw BackendPreflightProtocolMismatch(upgrade.cliDiagnostic(secret))
        } catch (failure: Exception) {
            throw CliCredentialFailure("Password sign-in failed.", failure, secret)
        }
    }

    fun reportRelogin(rejected: Throwable, credential: String) =
        reportCliRelogin(rejected, credential, terminal.write)

    private suspend fun choosePassword(): Boolean {
        if (!terminal.isInteractive()) return false
        val choice = terminal.prompt("Sign in with a browser [Enter], or enter p for a terminal password:")
            ?: throw CliLoginCancelled()
        return when (choice.trim().lowercase()) {
            "", "b", "browser" -> false
            "p", "password" -> true
            else -> error("Choose browser or password to sign in.")
        }
    }
}

internal suspend fun presentCliBrowserApproval(
    verificationUri: String,
    userCode: String,
    output: (String) -> Unit,
    openBrowser: suspend (String) -> OpenExternalUrlResult = ::openExternalUrl,
) {
    // These are the public operator approval values, not the private device polling credential.
    output("Open this address to approve sign-in: $verificationUri")
    output("Verification code: $userCode")
    val diagnostic = try {
        when (val opened = openBrowser(verificationUri)) {
            OpenExternalUrlResult.Started -> null
            is OpenExternalUrlResult.Failed -> opened.message.redactCliDiagnostic(listOf(verificationUri, userCode))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        failure.cliDiagnostic(verificationUri).redactCliDiagnostic(listOf(userCode))
    }
    if (diagnostic != null) {
        output("Could not confirm opening a browser here: $diagnostic\nCheck your browser first; if it did not open, open the address on any device and use the code above.")
    }
}

internal fun reportCliRelogin(rejected: Throwable, credential: String, output: (String) -> Unit) {
    output("The existing cloud credential was rejected; starting sign-in again.\n${rejected.cliDiagnostic(credential)}")
}

internal suspend fun resolveClientLoginBackendUrl(
    explicitUrl: String?,
    configPath: Path,
    env: (String) -> String?,
    fileSystem: CoroutineFileSystem,
): String? {
    val url = explicitUrl
        ?: env(KodexBackendUrlEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
        ?: ClientConfigStore.load(configPath, fileSystem)?.backendUrl
    return url?.let(::parseCloudBackendUrl)
}

@Serializable
internal enum class TuiSignInMode(val wireValue: String, val onlyIfAbsent: Boolean) {
    @SerialName("initial")
    Initial("initial", onlyIfAbsent = false),

    @SerialName("relogin")
    AfterSignOut("relogin", onlyIfAbsent = true),
    ;

    companion object {
        fun fromWireValue(value: String): TuiSignInMode? = entries.firstOrNull { it.wireValue == value }
    }
}

internal data class TuiSignInHandoff(
    val backendUrl: String,
    val mode: TuiSignInMode,
)

/**
 * Resolves a validated pre-login TUI sign-in handoff from the one-shot [CliLauncherRecovery]
 * startup state captured and cleared at process entry (§3). Never reads legacy launcher variables.
 */
internal suspend fun resolveTuiSignInHandoff(
    startupState: CliReentryStartupState? = null,
): TuiSignInHandoff? {
    val effectiveState = startupState
        ?: currentCoroutineContext()[CliLauncherRecovery]?.startupState
        ?: return null
    return resolveTuiSignInHandoffFromState(effectiveState)
}

internal fun resolveTuiSignInHandoffFromState(
    startupState: CliReentryStartupState,
): TuiSignInHandoff? = when (startupState) {
    CliReentryStartupState.None -> null
    is CliReentryStartupState.Invalid -> throw CliReentryVerificationException(startupState.reason)
    is CliReentryStartupState.Captured -> {
        val payload = startupState.payload
        val preLogin = payload.authBinding as? CliReentryAuthBinding.PreLogin ?: return null
        if (payload.operationKind != CliReentryOperationKind.TuiPreLoginPreflight) return null
        TuiSignInHandoff(
            backendUrl = payload.backendUrl,
            mode = preLogin.tuiSignInMode,
        )
    }
}

internal suspend fun resolveTuiCloudBackendConfig(
    home: Path,
    env: (String) -> String? = ::environmentVariable,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    preflightProtocol: suspend (String) -> Unit = { preflightCloudBackendProtocol(it, allowCliLoopback(env)) },
    preflight: suspend (String, String) -> Unit = { url, token -> preflightCloudBackendSession(url, token) },
    login: CliCloudLogin = CliCloudLogin(),
    currentWorkingDirectory: () -> String? = ::cliCurrentWorkingDirectory,
): CloudBackendConfig {
    val configured = try {
        resolveCloudBackendConfig(env = env, defaultHome = { home }, fileSystem = fileSystem)
    } catch (_: MissingCloudBackendConfigurationException) {
        null
    }
    if (configured != null) {
        val target = CliReentryPreflightTarget.Credential(
            operationKind = CliReentryOperationKind.TuiSessionPreflight,
            backendUrl = configured.backendUrl,
            token = configured.token,
            credentialSource = configured.credentialSource.toReentryCredentialSource(),
            workingDirectory = currentWorkingDirectory(),
            contextHeaders = CliContextHeaders(env),
        )
        try {
            withLauncherPreflight(target) { preflight(configured.backendUrl, configured.token) }
            return configured
        } catch (rejected: CloudBackendAuthenticationRequiredException) {
            login.reportRelogin(rejected, configured.token)
        }
    } else {
        currentCoroutineContext()[CliLauncherRecovery]?.ensureNotExpectingCredentialReentry()
    }
    val path = resolveClientConfigPath(env = env, defaultHome = { home })
    val url = configured?.backendUrl ?: resolveClientLoginBackendUrl(null, path, env, fileSystem)
        ?: login.promptForBackendUrl()
    return signInTui(
        url = url,
        path = path,
        env = env,
        fileSystem = fileSystem,
        preflightProtocol = preflightProtocol,
        preflight = preflight,
        login = login,
        mode = TuiSignInMode.Initial,
        currentWorkingDirectory = currentWorkingDirectory,
    )
}

/** Explicitly sign in rather than resolving any existing credential after local sign-out. */
internal suspend fun signInTui(
    url: String,
    path: Path,
    env: (String) -> String? = ::environmentVariable,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    preflightProtocol: suspend (String) -> Unit = { preflightCloudBackendProtocol(it, allowCliLoopback(env)) },
    preflight: suspend (String, String) -> Unit,
    login: CliCloudLogin,
    mode: TuiSignInMode = TuiSignInMode.Initial,
    currentWorkingDirectory: () -> String? = ::cliCurrentWorkingDirectory,
): CloudBackendConfig {
    val allowLoopback = allowCliLoopback(env)
    val normalizedUrl = validateBackendEndpoint(parseCloudBackendUrl(url), allowLoopback).httpBaseUrl
    val target = CliReentryPreflightTarget.PreLogin(
        backendUrl = normalizedUrl,
        tuiSignInMode = mode,
        workingDirectory = currentWorkingDirectory(),
        contextHeaders = CliContextHeaders(env),
    )
    withLauncherPreflight(target) {
        preflightProtocol(normalizedUrl)
    }
    val token = login.login(
        normalizedUrl,
        CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "Kodex TUI"),
        allowInsecureLoopback = allowLoopback,
    )
    preflight(normalizedUrl, token)
    val saved = ClientAgentConfigStore.saveClientAuth(
        path,
        normalizedUrl,
        validateBackendTokenValue(token),
        fileSystem,
        onlyIfAbsent = mode.onlyIfAbsent,
    )
    return CloudBackendConfig(
        normalizedUrl,
        token,
        saved?.let { CloudCredentialSource.File(it) } ?: CloudCredentialSource.Unsaved,
    )
}
