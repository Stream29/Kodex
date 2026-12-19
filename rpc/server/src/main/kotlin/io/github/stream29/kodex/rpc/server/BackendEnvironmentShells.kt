package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.backend.http.globalRejection

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellName
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Host binding for per-environment shell catalog queries, mutations, and live host re-probes. */
public interface BackendEnvironmentShells {
    public suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    public suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
}

/** In-memory [BackendEnvironmentShells] for stateless test fixtures without PostgreSQL. */
public class InMemoryBackendEnvironmentShells(
    private val environmentsProvider: () -> List<EnvironmentDescriptor>,
) : BackendEnvironmentShells {
    private val mutex = Mutex()
    private val catalogs = linkedMapOf<EnvironmentId, EnvironmentShellCatalog>()

    public suspend fun seedCatalog(catalog: EnvironmentShellCatalog) {
        mutex.withLock { save(catalog) }
    }

    override suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
        mutex.withLock { catalog(environmentId) }

    override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog = mutex.withLock {
        val current = catalog(request.environmentId)
        val name = validateName(request.name)
        val existing = current.shells.firstOrNull { it.name == name }
        if (existing?.spec is EnvironmentShellSpec.Direct) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Shell name '$name' is already used by a direct shell.")
        }
        when (request.mode) {
            UpsertEnvironmentShellMode.CreateOnly -> if (existing != null) {
                throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Shell '$name' already exists.")
            }
            UpsertEnvironmentShellMode.UpdateOnly -> if (existing == null) {
                throw globalRejection(BusinessErrorCode.SHELL_NOT_REGISTERED, "Registered shell '$name' was not found.")
            }
        }
        if (current.shells.none { it.name == request.base && it.spec is EnvironmentShellSpec.Direct }) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Base '${request.base}' must be an available direct shell.")
        }
        if (request.script.isBlank() || '\u0000' in request.script || '\u0000' in request.description) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "A nonblank script and NUL-free script and description are required.")
        }
        val descriptor = EnvironmentShellDescriptor(
            name, EnvironmentShellSpec.Derived(request.base, request.script), request.description,
        )
        save(current.copy(shells = current.shells.filterNot { it.name == name } + descriptor))
    }

    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog = mutex.withLock {
        val current = catalog(request.environmentId)
        val name = validateName(request.name)
        val target = current.shells.firstOrNull { it.name == name }
            ?: throw globalRejection(BusinessErrorCode.SHELL_NOT_REGISTERED, "Registered shell '$name' was not found.")
        if (target.spec is EnvironmentShellSpec.Direct) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Auto-detected shell '$name' cannot be removed.")
        }
        save(current.copy(shells = current.shells - target))
    }

    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
        mutex.withLock { catalog(environmentId, requireOnline = true) }

    private fun validateName(raw: String): String = try {
        ShellName(raw).value
    } catch (failure: IllegalArgumentException) {
        throw globalRejection(BusinessErrorCode.INVALID_REQUEST, failure.message ?: "Invalid shell name.")
    }

    private fun catalog(environmentId: EnvironmentId, requireOnline: Boolean = false): EnvironmentShellCatalog {
        val env = environmentsProvider().firstOrNull { it.environmentId == environmentId && it.status != EnvironmentStatus.Revoked }
            ?: throw globalRejection(
                BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                "Environment '${environmentId.value}' does not exist or has been revoked.",
            )
        if (requireOnline && env.status != EnvironmentStatus.Online) {
            throw globalRejection(BusinessErrorCode.UNAVAILABLE, "Environment '${environmentId.value}' is offline.")
        }
        catalogs[environmentId]?.let { return it }
        fun direct(name: String, kind: ShellKind, executable: String, version: String) =
            EnvironmentShellDescriptor(name, EnvironmentShellSpec.Direct(kind, executable, version = version))
        val shells = when (env.osPlatform) {
            OsPlatform.Windows -> listOf(direct("pwsh", ShellKind.PowerShell, "pwsh.exe", "7.4.0"))
            OsPlatform.Macos -> listOf(
                direct("zsh", ShellKind.Zsh, "/bin/zsh", "5.9"),
                direct("bash", ShellKind.Bash, "/bin/bash", "3.2"),
            )
            OsPlatform.Linux -> listOf(
                direct("bash", ShellKind.Bash, "/bin/bash", "5.2"),
                direct("sh", ShellKind.Sh, "/bin/sh", "ok"),
            )
        }
        return save(EnvironmentShellCatalog(environmentId, env.osPlatform, shells = shells))
    }

    private fun save(catalog: EnvironmentShellCatalog): EnvironmentShellCatalog {
        val (direct, derived) = catalog.shells.partition { it.spec is EnvironmentShellSpec.Direct }
        val names = direct.mapTo(linkedSetOf()) { it.name }
        val default = catalog.defaultShell?.takeIf { it in names } ?: names.firstOrNull()
        val shells = direct.map { it.copy(isDefault = it.name == default, available = true, unavailableReason = null) } +
            derived.sortedBy { it.name }.map {
                val base = (it.spec as EnvironmentShellSpec.Derived).base
                val available = base in names
                it.copy(
                    isDefault = false,
                    available = available,
                    unavailableReason = if (available) null else "Base direct shell '$base' is currently unavailable.",
                )
            }
        return catalog.copy(defaultShell = default, shells = shells).also { catalogs[catalog.environmentId] = it }
    }
}
