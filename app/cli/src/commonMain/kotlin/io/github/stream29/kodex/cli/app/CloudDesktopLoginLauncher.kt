package io.github.stream29.kodex.cli.app

import dev.kauri.framework.openEmbeddedResource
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
    val config = try {
        resolveCloudBackendConfig(target, defaultHome = { home })
    } catch (_: MissingCloudBackendConfigurationException) {
        null
    }

    suspend fun openFrontend(url: String): Int = runLocalWebFrontend(
        url = url,
        window = window,
        stopRequested = ::desktopStopSignalReceived,
        engine = engine,
    )

    installDesktopSignals()
    if (config != null) {
        try {
            return withCloudDesktopFrontendHost(
                backendUrl = config.backendUrl,
                token = config.token,
                backendLabel = cloudBackendDisplayLabel(config.backendUrl),
                openResource = ::openEmbeddedResource,
                newSecret = ::newDesktopSecret,
            ) { openFrontend(it) }
        } catch (_: DesktopFrontendAuthenticationRequiredException) {
            // Only an authentication rejection from the existing host's startup preflight
            // switches to sign-in; network, forbidden and protocol failures keep their diagnosis.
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
        openResource = ::openEmbeddedResource,
        newSecret = ::newDesktopSecret,
    ) { openFrontend(it) }
}
