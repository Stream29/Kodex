package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import io.github.stream29.kodex.utils.shellclient.ShellName
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Host binding for per-environment shell catalog queries, mutations, and live host re-probes. */
public interface BackendEnvironmentShells {
    public suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    public suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog
    public suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
}

/** In-memory [BackendEnvironmentShells] for stateless test fixtures without PostgreSQL. */
public class InMemoryBackendEnvironmentShells(
    private val environmentsProvider: () -> List<EnvironmentDescriptor>,
) : BackendEnvironmentShells {
    private val mutex = Mutex()
    private val catalogs = linkedMapOf<EnvironmentId, EnvironmentShellCatalog>()

    public suspend fun seedCatalog(catalog: EnvironmentShellCatalog) {
        mutex.withLock {
            catalogs[catalog.environmentId] = project(catalog)
        }
    }

    override suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog = mutex.withLock {
        val env = activeEnvOrReject(environmentId)
        val existing = catalogs.getOrPut(environmentId) { defaultCatalog(env) }
        project(existing)
    }

    override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog = mutex.withLock {
        val env = activeEnvOrReject(request.environmentId)
        val current = catalogs.getOrPut(request.environmentId) { defaultCatalog(env) }
        val name = try {
            ShellName(request.name).value
        } catch (failure: IllegalArgumentException) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, failure.message ?: "Invalid shell name.")
        }
        val existing = current.shells.firstOrNull { it.name == name }
        if (existing?.source == EnvironmentShellSource.AutoDetected) {
            throw globalRejection(
                BusinessErrorCode.INVALID_REQUEST,
                "Shell name '$name' is already used by an auto-detected shell.",
            )
        }
        when (request.mode) {
            UpsertEnvironmentShellMode.CreateOnly -> if (existing != null) {
                throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Shell '$name' already exists.")
            }
            UpsertEnvironmentShellMode.UpdateOnly -> if (existing == null) {
                throw globalRejection(BusinessErrorCode.SHELL_NOT_REGISTERED, "Registered shell '$name' was not found.")
            }
        }
        when (val spec = request.spec) {
            is ShellLaunchSpec.Direct -> if (spec.executable.isBlank()) {
                throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Direct shell executable must not be blank.")
            }
            is ShellLaunchSpec.Derived -> {
                if (spec.script.isBlank()) {
                    throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Derived shell script must not be blank.")
                }
                val base = current.shells.firstOrNull { it.name == spec.base }
                    ?: throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Base shell '${spec.base}' was not found.")
                if (base.kind == ShellKind.Python && request.kind != ShellKind.Python) {
                    throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Python base shells can only derive Python shells.")
                }
            }
        }
        val descriptor = EnvironmentShellDescriptor(
            name = name,
            kind = request.kind,
            source = EnvironmentShellSource.Registered,
            spec = request.spec,
            description = request.description,
        )
        val updated = project(current.copy(shells = current.shells.filterNot { it.name == name } + descriptor))
        catalogs[request.environmentId] = updated
        updated
    }

    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog = mutex.withLock {
        val env = activeEnvOrReject(request.environmentId)
        val current = catalogs.getOrPut(request.environmentId) { defaultCatalog(env) }
        val target = current.shells.firstOrNull { it.name == request.name }
            ?: throw globalRejection(BusinessErrorCode.SHELL_NOT_REGISTERED, "Registered shell '${request.name}' was not found.")
        if (target.source == EnvironmentShellSource.AutoDetected) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Auto-detected shell '${request.name}' cannot be removed.")
        }
        val dependents = current.shells
            .filter { (it.spec as? ShellLaunchSpec.Derived)?.base == request.name }
            .map { it.name }
        if (dependents.isNotEmpty()) {
            throw globalRejection(
                BusinessErrorCode.INVALID_REQUEST,
                "Cannot remove shell '${request.name}' because derived shells depend on it: ${dependents.joinToString(", ")}.",
            )
        }
        val nextOverride = if (current.defaultShellOverride == request.name) null else current.defaultShellOverride
        val updated = project(
            current.copy(
                defaultShellOverride = nextOverride,
                shells = current.shells.filterNot { it.name == request.name },
            ),
        )
        catalogs[request.environmentId] = updated
        updated
    }

    override suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog = mutex.withLock {
        val env = activeEnvOrReject(request.environmentId)
        val current = catalogs.getOrPut(request.environmentId) { defaultCatalog(env) }
        val targetName = request.name
        if (targetName != null) {
            val target = current.shells.firstOrNull { it.name == targetName }
                ?: throw globalRejection(BusinessErrorCode.SHELL_NOT_REGISTERED, "Unknown shell '$targetName'.")
            if (!target.available) {
                throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Shell '$targetName' is currently unavailable.")
            }
        }
        val updated = project(current.copy(defaultShellOverride = targetName))
        catalogs[request.environmentId] = updated
        updated
    }

    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog = mutex.withLock {
        val env = activeEnvOrReject(environmentId)
        if (env.status != EnvironmentStatus.Online) {
            throw globalRejection(
                BusinessErrorCode.UNAVAILABLE,
                "Environment '${environmentId.value}' is offline and cannot refresh shells.",
            )
        }
        val current = catalogs.getOrPut(environmentId) { defaultCatalog(env) }
        val updated = project(current)
        catalogs[environmentId] = updated
        updated
    }

    private fun activeEnvOrReject(environmentId: EnvironmentId): EnvironmentDescriptor =
        environmentsProvider().firstOrNull { it.environmentId == environmentId && it.status != EnvironmentStatus.Revoked }
            ?: throw globalRejection(
                BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                "Environment '${environmentId.value}' does not exist or has been revoked.",
            )

    private fun defaultCatalog(env: EnvironmentDescriptor): EnvironmentShellCatalog {
        val shells = when (env.osPlatform) {
            OsPlatform.Windows -> listOf(
                EnvironmentShellDescriptor(
                    name = "pwsh",
                    kind = ShellKind.PowerShell,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "pwsh.exe"),
                    version = "7.4.0",
                    isDefault = true,
                ),
            )
            OsPlatform.Macos -> listOf(
                EnvironmentShellDescriptor(
                    name = "zsh",
                    kind = ShellKind.Zsh,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/zsh"),
                    version = "5.9",
                    isDefault = true,
                ),
                EnvironmentShellDescriptor(
                    name = "bash",
                    kind = ShellKind.Bash,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/bash"),
                    version = "3.2",
                ),
            )
            OsPlatform.Linux -> listOf(
                EnvironmentShellDescriptor(
                    name = "bash",
                    kind = ShellKind.Bash,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/bash"),
                    version = "5.2",
                    isDefault = true,
                ),
                EnvironmentShellDescriptor(
                    name = "sh",
                    kind = ShellKind.Sh,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/sh"),
                    version = "ok",
                ),
            )
        }
        val hostDefault = shells.firstOrNull()?.name
        return EnvironmentShellCatalog(
            environmentId = env.environmentId,
            osPlatform = env.osPlatform,
            defaultShell = hostDefault,
            hostDefaultShell = hostDefault,
            defaultShellOverride = null,
            shells = shells,
        )
    }

    private fun project(catalog: EnvironmentShellCatalog): EnvironmentShellCatalog {
        val effective = catalog.defaultShellOverride
            ?: catalog.hostDefaultShell?.takeIf { host -> catalog.shells.any { it.name == host && it.available } }
            ?: catalog.shells.firstOrNull { it.source == EnvironmentShellSource.AutoDetected && it.available }?.name
        val auto = catalog.shells.filter { it.source == EnvironmentShellSource.AutoDetected }
        val reg = catalog.shells.filter { it.source == EnvironmentShellSource.Registered }.sortedBy { it.name }
        return catalog.copy(
            defaultShell = effective,
            shells = (auto + reg).map { it.copy(isDefault = it.name == effective) },
        )
    }
}
