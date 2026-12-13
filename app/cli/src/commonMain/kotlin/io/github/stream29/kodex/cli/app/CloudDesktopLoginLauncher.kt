package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.awaitCloudDeviceLogin
import io.github.stream29.kodex.clientagent.loginCloudDeviceWithPassword
import io.github.stream29.kodex.clientagent.requestCloudDeviceLogin
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.io.files.Path

internal suspend fun runDesktopFrontendWithLogin(
    target: CliBackendTarget?,
    home: Path,
    window: Boolean,
    engine: LocalAppEngine,
): Int {
    installDesktopSignals()
    return withLocalWebFrontend(window, ::desktopStopSignalReceived, engine) { openFrontend ->
        serveDesktopFrontendWithLogin(
            target, home,
            openConfigured = { config ->
                try {
                    withLauncherPreflight(config.backendUrl) {
                        withCloudDesktopFrontendHost(
                            protocolVersion = GeneratedKodexApplicationVersion,
                            backendUrl = config.backendUrl,
                            token = config.token,
                            backendLabel = cloudBackendDisplayLabel(config.backendUrl),
                            newSecret = ::newDesktopSecret,
                        ) { launchUrl ->
                            openPrivateDesktopUrl(launchUrl, "Could not open the desktop frontend.", openFrontend)
                        }
                    }
                } catch (rejected: DesktopFrontendAuthenticationRequiredException) {
                    throw CloudBackendAuthenticationRequiredException(
                        "Cloud backend rejected the desktop credential.", rejected, config.token,
                    )
                }
            },
            openConnect = { defaultUrl, save ->
                val device = CloudDeviceLoginTarget(
                    CloudDeviceLoginRole.Frontend,
                    if (window) "Kodex App" else "Kodex Web",
                )
                withCloudDesktopConnectHost(
                    protocolVersion = GeneratedKodexApplicationVersion,
                    defaultBackendUrl = defaultUrl,
                    login = DesktopConnectLogin(
                        withPassword = { url, username, password ->
                            loginCloudDeviceWithPassword(url, username, password, device)
                        },
                        requestApproval = { url ->
                            val approval = requestCloudDeviceLogin(url, device)
                            DesktopBrowserApproval(approval.userCode, approval.verificationUri) { awaitCloudDeviceLogin(approval) }
                        },
                        save = save,
                    ),
                    newSecret = ::newDesktopSecret,
                ) { launchUrl ->
                    openPrivateDesktopUrl(launchUrl, "Could not open desktop sign-in.", openFrontend)
                }
            },
        )
    }
}

internal suspend fun serveDesktopFrontendWithLogin(
    target: CliBackendTarget?,
    home: Path,
    openConfigured: suspend (CloudBackendConfig) -> Int,
    openConnect: suspend (defaultUrl: String?, save: suspend (String, String) -> Unit) -> Int,
    env: (String) -> String? = ::environmentVariable,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
): Int {
    if (target?.token != null) {
        // Explicit credentials are never renewed here and cannot enter the path that writes auth.yml.
        return openConfigured(resolveCloudBackendConfig(target, env, defaultHome = { home }, fileSystem = fileSystem))
    }
    val config = try {
        resolveCloudBackendConfig(target, env, defaultHome = { home }, fileSystem = fileSystem)
    } catch (_: MissingCloudBackendConfigurationException) {
        null
    }

    if (config != null) {
        try {
            return openConfigured(config)
        } catch (rejected: CloudBackendAuthenticationRequiredException) {
            // Only an authentication rejection from the existing host's startup preflight
            // switches to sign-in; network, forbidden and protocol failures keep their diagnosis.
            reportCliRelogin(rejected, config.token) { printCliMessage(it, true) }
        }
    }

    val configPath = resolveClientConfigPath(env = env, defaultHome = { home })
    val defaultUrl = config?.backendUrl
        ?: resolveClientLoginBackendUrl(target?.backendUrl, configPath, env, fileSystem)
    return openConnect(defaultUrl) { url, token ->
        ClientConfigStore.save(configPath, url, token, fileSystem)
    }
}

internal suspend fun openPrivateDesktopUrl(url: String, failureMessage: String, open: suspend (String) -> Int): Int {
    val ticket = url.substringAfter("?ticket=", missingDelimiterValue = url)
    return withCliCredentialDiagnostics(failureMessage, ticket) { open(url) }
}
