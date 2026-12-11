package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.awaitCloudDeviceLogin
import io.github.stream29.kodex.clientagent.loginCloudDeviceWithPassword
import io.github.stream29.kodex.clientagent.requestCloudDeviceLogin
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
        serveDesktopFrontendWithLogin(target, home, window, openFrontend)
    }
}

private suspend fun serveDesktopFrontendWithLogin(
    target: CliBackendTarget?,
    home: Path,
    window: Boolean,
    openFrontend: suspend (String) -> Int,
): Int {
    val config = try {
        resolveCloudBackendConfig(target, defaultHome = { home })
    } catch (_: MissingCloudBackendConfigurationException) {
        null
    }

    if (config != null) {
        try {
            return withLauncherPreflight(config.backendUrl) {
                withCloudDesktopFrontendHost(
                    backendUrl = config.backendUrl,
                    token = config.token,
                    backendLabel = cloudBackendDisplayLabel(config.backendUrl),
                    newSecret = ::newDesktopSecret,
                ) { launchUrl ->
                    openPrivateDesktopUrl(launchUrl, "Could not open the desktop frontend.", openFrontend)
                }
            }
        } catch (rejected: DesktopFrontendAuthenticationRequiredException) {
            // Only an authentication rejection from the existing host's startup preflight
            // switches to sign-in; network, forbidden and protocol failures keep their diagnosis.
            reportCliRelogin(rejected, config.token) { printCliMessage(it, true) }
        }
    }

    val configPath = resolveClientConfigPath(defaultHome = { home })
    val defaultUrl = config?.backendUrl
        ?: resolveClientLoginBackendUrl(target?.backendUrl, configPath, ::environmentVariable, SystemCoroutineFileSystem)
    val device = CloudDeviceLoginTarget(
        CloudDeviceLoginRole.Frontend,
        if (window) "Kodex App" else "Kodex Web",
    )
    return withCloudDesktopConnectHost(
        defaultBackendUrl = defaultUrl,
        login = DesktopConnectLogin(
            withPassword = { url, username, password -> loginCloudDeviceWithPassword(url, username, password, device) },
            requestApproval = { url ->
                val approval = requestCloudDeviceLogin(url, device)
                DesktopBrowserApproval(approval.userCode, approval.verificationUri) { awaitCloudDeviceLogin(approval) }
            },
            save = { url, token -> ClientConfigStore.save(configPath, url, token) },
        ),
        newSecret = ::newDesktopSecret,
    ) { launchUrl ->
        openPrivateDesktopUrl(launchUrl, "Could not open desktop sign-in.", openFrontend)
    }
}

internal suspend fun openPrivateDesktopUrl(url: String, failureMessage: String, open: suspend (String) -> Int): Int {
    val ticket = url.substringAfter("?ticket=", missingDelimiterValue = url)
    return withCliCredentialDiagnostics(failureMessage, ticket) { open(url) }
}
