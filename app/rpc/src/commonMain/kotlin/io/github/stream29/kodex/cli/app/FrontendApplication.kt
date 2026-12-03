@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.createOpenAiLoginViewModel
import io.github.stream29.kodex.app.settings.createSessionSettingsViewModel
import io.github.stream29.kodex.app.settings.createSettingsViewModel
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.rpc.*
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*

public actual suspend fun <R> withFrontendApplication(
    connection: FrontendRpcConnection,
    workingDirectory: String,
    applicationWidth: Int?,
    backendUrl: String?,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R = coroutineScope {
    val cwd = workingDirectory
    val owner = Job(coroutineContext[Job])
    val frontendScope = CoroutineScope(coroutineContext + owner)
    var application: ApplicationViewModel? = null
    var views: RpcSessionViews? = null
    var global: RpcGlobalSettings? = null
    var failure: Throwable? = null
    try {
        val services = RpcServices(RestoringRpcClient(connection))
        val boundGlobalRpc = { RpcServices(RestoringRpcClient(connection.bindOperation())).global }
        val accessBackendUrl = backendUrl?.let { url ->
            try {
                validateRemoteBackendUrl(url, allowInsecureLoopback = true)
                parseNormalizedBackendEndpoint(url).httpBaseUrl
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val unhandledErrors = MutableSharedFlow<String?>(
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val reportUnhandledError: (Throwable) -> Unit = { error ->
            if (error !is CancellationException) {
                ApplicationLogger.error(error) { "Application operation failed." }
                unhandledErrors.tryEmit(error.message)
            }
        }
        val settings = RpcGlobalSettings.open(services.global, frontendScope, applicationWidth ?: 0)
            .also { global = it }
        lateinit var root: ApplicationViewModel
        val sessionViews = RpcSessionViews(
            frontendScope, services, settings.models, reportUnhandledError,
            connectionAvailable = { connection.available },
            environments = settings.environments,
        ).also { views = it }
        connection.onReconnection { client, isConnected ->
            sessionViews.reactivate(RpcServices(RestoringRpcClient(client)), isConnected)
        }
        val draftFactory = DefaultNewSessionViewModelFactory(sessionViews, sessionViews, settings, frontendScope)
        val directoryPicker = { path: String, environmentId: String ->
            val normalizedEnv = environmentId.trim()
            val envDescriptor = settings.environments.value.firstOrNull { it.environmentId.value == normalizedEnv }
            val envLabel = envDescriptor?.displayName?.takeIf(String::isNotBlank)
                ?: envDescriptor?.hostname?.takeIf(String::isNotBlank)
                ?: normalizedEnv.takeIf(String::isNotBlank)
            val deps = object : DirectoryPickerDependencies {
                override val browser = RpcDirectoryPickerBrowser(services.global, path, normalizedEnv)
            }
            createDirectoryPickerViewModel(path, deps, frontendScope, normalizedEnv, envLabel)
        }
        val onlineIds = settings.environments.value.filter { it.status == EnvironmentStatus.Online }
            .mapTo(mutableSetOf()) { it.environmentId.value }
        val recentEnvironment = if (onlineIds.isEmpty()) null else try {
            services.global.listSessionGroups()
                .filter { it.environmentId in onlineIds }
                .maxByOrNull { it.latestUpdatedAt?.toEpochMilliseconds() ?: Long.MIN_VALUE }?.environmentId
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ApplicationLogger.debug(failure) { "Couldn't read recent session environment; using online inventory." }
            null
        }
        root = createApplicationViewModel(
            sessionViews, draftFactory,
            SettingsViewModelFactory { arguments ->
                val source = if (arguments.agent != null) {
                    val selected = arguments.agent as? RpcAgentViewModel ?: error("Unknown frontend Agent view.")
                    RpcSessionSettingsSource(
                        selected, frontendScope, arguments.isAgentPageCurrent,
                        canRenameSession = arguments.target?.rootAgent?.value === selected,
                    )
                } else when (val target = arguments.target) {
                    is RpcSessionView -> RpcSessionSettingsSource(target, frontendScope)
                    null -> UnavailableSessionSettingsDataSource
                    else -> error("Unknown frontend Session view.")
                }
                val targetEnvId = arguments.agent?.environmentId?.value?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: arguments.target?.environmentId?.value?.trim()
                        ?.takeIf(String::isNotEmpty)
                    ?: run {
                        val nav = root.navigation.value
                        val tab = nav.tabs.firstOrNull { it.agent.value === arguments.agent }
                        var ancestor = tab?.let { nav.parentAgentIds[it.agentId] }
                        val visited = mutableSetOf<io.github.stream29.kodex.agentstorage.cleanmodels.AgentId>()
                        var found: String? = null
                        while (ancestor != null && visited.add(ancestor) && found == null) {
                            found = nav.tabs.firstOrNull { it.agentId == ancestor }
                                ?.environmentId?.value?.trim()
                                ?.takeIf(String::isNotEmpty)
                            ancestor = nav.parentAgentIds[ancestor]
                        }
                        found.orEmpty()
                    }
                createSettingsViewModel(
                    arguments.initialPage,
                    RpcGlobalEditor(settings, services.global, frontendScope, cwd, boundGlobalRpc),
                    createSessionSettingsViewModel(
                        SessionSettingsDependencies(
                            source,
                            settings.models,
                            createDirectoryPicker = { path -> directoryPicker(path, targetEnvId) },
                        ),
                        frontendScope,
                    ),
                    RpcNewSessionSettings(settings, frontendScope),
                    createAccessSettingsViewModel(
                        RpcAccessSettingsDataSource(boundGlobalRpc), frontendScope, accessBackendUrl,
                    ),
                )
            },
            OpenAiLoginViewModelFactory {
                val target = OAuthTarget.OpenAi(settings.settings.value.authSource)
                createOpenAiLoginViewModel(
                    dependencies = OpenAiLoginDependencies {
                        startRpcOAuth(boundGlobalRpc(), target, frontendScope)
                    },
                    ownerScope = frontendScope,
                )
            },
            directoryPicker,
            NewSessionViewModelArguments(cwd, recentEnvironment.orEmpty(), backendUrl),
            CoroutineScope(frontendScope.coroutineContext + CoroutineExceptionHandler { _, error ->
                reportUnhandledError(error)
            }),
            sessionGroups = RpcApplicationSessionCatalog(services, sessionViews, settings.environments),
        )
        application = root
        frontendScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                unhandledErrors.collect { message ->
                    try {
                        if (services.global.reportFrontendError(message) == FrontendErrorAdmission.RejectedOverload) {
                            ApplicationLogger.warn { "Frontend error observation was rejected by the backend queue." }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ApplicationLogger.warn { "Frontend error observation could not be admitted." }
                    }
                }
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { ApplicationLogger.error(error) { "Notification subscription ended." } }
        }
        val result = KodexApplication(
            root,
            settings.frontend.settings.projectState { it.newLineKey },
            createSidebarSettingsViewModel(settings, frontendScope, applicationWidth != null),
            reportUnhandledError,
            connection.state,
            connection.failureReason,
        )
        render(result)
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        withContext(NonCancellable) {
            val original = failure
            suspend fun cleanup(action: suspend () -> Unit) {
                try { action() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            cleanup { application?.close() }
            cleanup { views?.close() }
            cleanup { global?.close() }
            cleanup { owner.cancelAndJoin() }
            cleanup { application?.shutdown() }
            if (original == null) failure?.let { throw it }
        }
    }
}

private val ApplicationLogger = KotlinLogging.logger {}
