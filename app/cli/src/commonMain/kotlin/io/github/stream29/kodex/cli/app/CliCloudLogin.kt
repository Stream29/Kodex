@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.app.logininterop.kodex_login_is_terminal
import io.github.stream29.kodex.cli.app.logininterop.kodex_password_begin
import io.github.stream29.kodex.cli.app.logininterop.kodex_password_end
import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.awaitCloudDeviceLogin
import io.github.stream29.kodex.clientagent.loginCloudDeviceWithPassword
import io.github.stream29.kodex.clientagent.requestCloudDeviceLogin
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.externalurl.openExternalUrl
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path

private val CliLoginInput = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.CliLoginInput")

internal class CliLoginTerminal(
    val isInteractive: () -> Boolean = { kodex_login_is_terminal() != 0 },
    val prompt: suspend (String) -> String? = { message ->
        withContext(CliLoginInput) {
            printCliMessage(message, true)
            readlnOrNull()
        }
    },
    val readHiddenPassword: suspend () -> String? = ::readCliHiddenPassword,
    val readStdinPassword: suspend () -> String = {
        withContext(CliLoginInput) {
            // Preserve password whitespace. Accept the conventional single trailing line ending.
            val text = try {
                readCliStdinTextStrict(limit = 64 * 1024)
            } catch (_: IllegalArgumentException) {
                error("Could not read a valid UTF-8 password from standard input (64 KiB maximum).")
            } catch (_: kotlin.text.CharacterCodingException) {
                error("Could not read a valid UTF-8 password from standard input.")
            }
            if (text.endsWith("\r\n")) text.dropLast(2) else text.removeSuffix("\n")
        }
    },
    val write: (String) -> Unit = { printCliMessage(it, true) },
)

private suspend fun readCliHiddenPassword(): String? = withContext(CliLoginInput) {
    check(kodex_password_begin() != 0) {
        "Could not disable terminal echo. Use browser sign-in or pipe the password with --password-stdin."
    }
    try {
        printCliMessage("Password (input hidden):", true)
        readlnOrNull()
    } finally {
        check(kodex_password_end() != 0) { "Could not restore terminal input mode." }
    }
}

internal class CliCloudLogin(
    private val terminal: CliLoginTerminal = CliLoginTerminal(),
    private val browserLogin: suspend (String, CloudDeviceLoginTarget, Boolean) -> String = { url, target, allowInsecure ->
        val challenge = requestCloudDeviceLogin(url, target, allowInsecure)
        presentCliBrowserApproval(challenge.verificationUri, challenge.userCode, terminal.write)
        awaitCloudDeviceLogin(challenge)
    },
    private val passwordLogin: suspend (String, String, String, CloudDeviceLoginTarget, Boolean) -> String =
        ::loginCloudDeviceWithPassword,
) {
    suspend fun promptForBackendUrl(options: CliDeviceLoginOptions? = null): String {
        check(options?.passwordStdin != true && terminal.isInteractive()) {
            "Missing cloud backend URL. Pass --backend-url or set $KodexBackendUrlEnvironmentVariable."
        }
        val answer = terminal.prompt("Cloud backend URL:") ?: error("Sign-in cancelled.")
        return parseCloudBackendUrl(answer)
    }

    suspend fun login(
        backendUrl: String,
        target: CloudDeviceLoginTarget,
        options: CliDeviceLoginOptions? = null,
        allowInsecureLoopback: Boolean = true,
    ): String {
        val password = options?.requestsPassword == true || choosePassword()
        if (!password) return browserLogin(backendUrl, target, allowInsecureLoopback)
        val fromStdin = options?.passwordStdin == true
        if (fromStdin) {
            check(!terminal.isInteractive()) { "Pipe a password with --password-stdin, or use --password for hidden input." }
        } else {
            check(terminal.isInteractive()) { "Hidden password input requires a terminal. Use --password-stdin or browser sign-in." }
        }
        val username = options?.username ?: terminal.prompt("Username:")?.trim()
        require(!username.isNullOrBlank()) { "Sign-in requires a username." }
        val secret = if (fromStdin) terminal.readStdinPassword() else terminal.readHiddenPassword()
        require(!secret.isNullOrEmpty()) { "Sign-in requires a password." }
        return withCliCredentialDiagnostics("Password sign-in failed.", secret) {
            passwordLogin(backendUrl, username, secret, target, allowInsecureLoopback)
        }
    }

    fun reportRelogin(rejected: Throwable, credential: String) =
        reportCliRelogin(rejected, credential, terminal.write)

    private suspend fun choosePassword(): Boolean {
        if (!terminal.isInteractive()) return false
        val choice = terminal.prompt("Sign in with a browser [Enter], or enter p for a terminal password:")
            ?: error("Sign-in cancelled.")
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
        output("Could not open a browser here: $diagnostic\nOpen the address on any device and use the code above.")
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
        ?: if (fileSystem.exists(configPath)) ClientConfigStore.load(configPath, fileSystem).backendUrl else null
    return url?.let(::parseCloudBackendUrl)
}

internal suspend fun resolveTuiCloudBackendConfig(
    target: CliBackendTarget?,
    home: Path,
    env: (String) -> String? = ::environmentVariable,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    preflight: suspend (String, String) -> Unit = ::preflightCloudBackendSession,
    login: CliCloudLogin = CliCloudLogin(),
): CloudBackendConfig {
    val configured = try {
        resolveCloudBackendConfig(target, env = env, defaultHome = { home }, fileSystem = fileSystem)
    } catch (missing: MissingCloudBackendConfigurationException) {
        if (target?.token != null) throw missing
        null
    }
    if (configured != null) {
        try {
            withLauncherPreflight(configured.backendUrl) { preflight(configured.backendUrl, configured.token) }
            return configured
        } catch (rejected: CloudBackendAuthenticationRequiredException) {
            if (target?.token != null) throw rejected
            login.reportRelogin(rejected, configured.token)
        }
    }
    val path = resolveClientConfigPath(env = env, defaultHome = { home })
    val url = configured?.backendUrl ?: resolveClientLoginBackendUrl(target?.backendUrl, path, env, fileSystem)
        ?: login.promptForBackendUrl()
    val token = login.login(url, CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "Kodex TUI"))
    withLauncherPreflight(url) { preflight(url, token) }
    ClientConfigStore.save(path, url, token, fileSystem)
    return CloudBackendConfig(url, token)
}
