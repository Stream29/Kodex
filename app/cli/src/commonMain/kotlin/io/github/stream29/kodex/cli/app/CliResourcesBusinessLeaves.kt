@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.cli.contract.CliArguments
import io.github.stream29.kodex.cli.contract.CliEffectiveSettingsDocument
import io.github.stream29.kodex.cli.contract.CliEnvironmentConnectOutput
import io.github.stream29.kodex.cli.contract.CliEnvironmentListRow
import io.github.stream29.kodex.cli.contract.CliEnvironmentRemoveOutput
import io.github.stream29.kodex.cli.contract.CliEnvironmentRenameOutput
import io.github.stream29.kodex.cli.contract.CliHookMutationResult
import io.github.stream29.kodex.cli.contract.CliHookRow
import io.github.stream29.kodex.cli.contract.CliRenderedOutput
import io.github.stream29.kodex.cli.contract.CliSettingsEditRejected
import io.github.stream29.kodex.cli.contract.CliSettingsFormatException
import io.github.stream29.kodex.cli.contract.CliTenantSettingsDocument
import io.github.stream29.kodex.cli.contract.CliUserSettingsDocument
import io.github.stream29.kodex.cli.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.contract.cliOperationBusinessFailureOutput
import io.github.stream29.kodex.cli.contract.cliOperationErrorCode
import io.github.stream29.kodex.cli.contract.cliOperationFailureOutput
import io.github.stream29.kodex.cli.contract.cliOperationItemsOutput
import io.github.stream29.kodex.cli.contract.cliOperationSuccessOutput
import io.github.stream29.kodex.cli.contract.cliOwner
import io.github.stream29.kodex.cli.contract.cliWireName
import io.github.stream29.kodex.cli.contract.decodeCliSettingsDocument
import io.github.stream29.kodex.cli.contract.parseKeyValuePair
import io.github.stream29.kodex.cli.contract.projectAcpClientDeleteResult
import io.github.stream29.kodex.cli.contract.projectAcpClientListResult
import io.github.stream29.kodex.cli.contract.projectAcpClientResult
import io.github.stream29.kodex.cli.contract.projectAcpClientUsageOutput
import io.github.stream29.kodex.cli.contract.projectCliEnvironments
import io.github.stream29.kodex.cli.contract.projectEffectiveSettings
import io.github.stream29.kodex.cli.contract.projectResourceScopeTransferResult
import io.github.stream29.kodex.cli.contract.projectTenantSettings
import io.github.stream29.kodex.cli.contract.projectUserSettings
import io.github.stream29.kodex.cli.contract.resolveTenantSettingsUpdate
import io.github.stream29.kodex.cli.contract.resolveUserSettingsUpdate
import io.github.stream29.kodex.cli.contract.toCliOperationOutcome
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.contract.http.BusinessRejectionDetail
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectBaseUrlSource
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookRequest
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val HttpConflictStatusCode: Int = 409
private const val HttpInternalServerErrorStatusCode: Int = 500
private const val HttpServiceUnavailableStatusCode: Int = 503

/**
 * Registers the 16 native CLI business leaves for the Resources group (`acp client`,
 * `environment`, `hook`, and `settings`) over shared [io.github.stream29.kodex.rpc.contract.http.GlobalBusiness]
 * routes without falling back to legacy `POST /api/cli`.
 */
internal fun CliBusinessLeafRegistryBuilder.registerResourcesLeaves() {
    registerAcpClientLeaves()
    registerEnvironmentLeaves()
    registerHookLeaves()
    registerSettingsLeaves()
}

// --- ACP Client Profiles (6 leaves) ---

private fun CliBusinessLeafRegistryBuilder.registerAcpClientLeaves() {
    command(CliCommandId.AcpClientList) { context, _ ->
        val configs = context.global.listAcpClientConfigs()
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectAcpClientListResult(configs)))
    }

    command(CliCommandId.AcpClientAdd) { context, arguments ->
        val id = arguments.option("--id")?.also {
            if (it.isBlank()) throw CliBusinessUsageException("ACP client profile ID must not be blank.")
        }
        val name = arguments.requiredOption("--name").also {
            if (it.isBlank()) throw CliBusinessUsageException("Client profile name must not be blank.")
        }
        val envSelector = arguments.requiredOption("--env").also {
            if (it.isBlank()) throw CliBusinessUsageException("Environment name must not be blank.")
        }
        val command = arguments.requiredOption("--command").also {
            if (it.isBlank() || '\u0000' in it) {
                throw CliBusinessUsageException("Command must not be blank or contain NUL bytes.")
            }
        }
        val execArgs = arguments.values("--arg").also { list ->
            if (list.any { '\u0000' in it }) {
                throw CliBusinessUsageException("Arguments must not contain NUL bytes.")
            }
        }
        val defaults = arguments.values("--default").associate { raw ->
            parseKeyValuePair(raw) ?: throw CliBusinessUsageException("Expected KEY=VALUE with a nonblank key.")
        }
        val scope = arguments.requireWriteScope()

        // R5: resolve environmentName authoritatively on the server in one G103 call.
        val created = context.global.upsertAcpClientConfigRequest(
            BusinessRequests.UpsertAcpClientConfig(
                id = id,
                name = name,
                environmentId = null,
                command = command,
                args = execArgs,
                defaults = defaults,
                scope = scope,
                environmentName = envSelector,
            ),
        )
        if (!arguments.flag("--probe")) {
            return@command CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectAcpClientResult(created)))
        }

        // Profile creation is already committed; forbid 426 command re-entry or replay on probe failure.
        context.markWriteOrStreamStarted()
        context.operationPhase = "probe"
        val probeDetails = listOf(
            CliOperationErrorDetail(
                type = "acp_probe",
                data = buildJsonObject {
                    put("client_id", created.id)
                    put("saved", true)
                },
            ),
        )
        val probed = try {
            context.global.probeAcpClientConfigOptions(created.id, cwd = null, scope = scope)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BusinessCallException) {
            return@command CliBusinessOutput.Rendered(
                renderAcpPostSaveProbeFailure(
                    clientId = created.id,
                    failure = failure,
                    probeDetails = probeDetails,
                    token = context.config.token,
                ),
            )
        } catch (failure: Exception) {
            val detail = failure.cliDiagnostic(context.config.token)
                .ifBlank { "unexpected error" }
            return@command CliBusinessOutput.Rendered(
                cliOperationFailureOutput(
                    code = "internal",
                    message = "ACP client '${created.id}' was saved, but probing failed: $detail",
                    phase = "probe",
                    outcome = CliOperationOutcome.Unknown,
                    details = probeDetails,
                    statusCode = HttpInternalServerErrorStatusCode,
                ),
            )
        }
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectAcpClientResult(probed)))
    }

    command(CliCommandId.AcpClientProbe) { context, arguments ->
        val id = arguments.requiredOption("--id").also {
            if (it.isBlank()) throw CliBusinessUsageException("ACP client profile ID must not be blank.")
        }
        val cwd = arguments.option("--cwd")?.also {
            if (it.isBlank() || '\u0000' in it) {
                throw CliBusinessUsageException("Working directory must not be blank or contain NUL bytes.")
            }
        }
        val probed = context.global.probeAcpClientConfigOptions(id = id, cwd = cwd, scope = arguments.requireWriteScope())
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectAcpClientResult(probed)))
    }

    command(CliCommandId.AcpClientUsage) { context, arguments ->
        val id = arguments.positionals.singleOrNull()?.takeIf(String::isNotBlank)
            ?: throw CliBusinessUsageException("ACP client ID must not be blank.")
        val cached = arguments.flag("--cached")
        val maxAge = arguments.option("--max-age")?.let { raw ->
            raw.toLongOrNull()?.takeIf { seconds -> seconds >= 0L }
                ?: throw CliBusinessUsageException("--max-age must be non-negative integer seconds.")
        }
        val config = context.global.listAcpClientConfigs().singleOrNull { it.id == id }
        val notFoundMessage = "ACP client profile '$id' was not found."
        if (config == null || (cached && arguments.flag("--scope") && config.owner.cliOwner() != arguments.option("--scope"))) {
            return@command CliBusinessOutput.Rendered(
                cliOperationBusinessFailureOutput(
                    code = BusinessErrorCode.ACP_CLIENT_NOT_FOUND,
                    phase = context.operationPhase,
                    message = notFoundMessage,
                    outcome = CliOperationOutcome.Rejected,
                ),
            )
        }
        context.operationPhase = "usage"
        val state = try {
            if (cached) {
                context.global.getAcpClientAccountUsage(id)
            } else {
                context.global.refreshAcpClientAccountUsage(id, maxAge, arguments.requireWriteScope())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BusinessCallException) {
            val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
            if (reported?.code != BusinessErrorCode.ACP_CLIENT_NOT_FOUND) throw failure
            return@command CliBusinessOutput.Rendered(
                cliOperationFailureOutput(
                    code = reported.code.cliOperationErrorCode(),
                    message = extractReportedMessage(reported, failure, context.config.token) ?: notFoundMessage,
                    phase = "usage",
                    outcome = reported.effect.toCliOperationOutcome(),
                    statusCode = reported.code.status,
                ),
            )
        }
        CliBusinessOutput.Rendered(
            projectAcpClientUsageOutput(id = id, owner = config.owner.cliOwner(), state = state, cached = cached),
        )
    }

    command(CliCommandId.AcpClientDelete) { context, arguments ->
        val id = arguments.requiredOption("--id").also {
            if (it.isBlank()) throw CliBusinessUsageException("ACP client profile ID must not be blank.")
        }
        val deleted = context.global.deleteAcpClientConfig(id = id, scope = arguments.requireWriteScope())
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectAcpClientDeleteResult(id = id, deleted = deleted)))
    }

    command(CliCommandId.AcpClientTransferScope) { context, arguments ->
        val id = arguments.requiredOption("--id").also {
            if (it.isBlank()) throw CliBusinessUsageException("ACP client profile ID must not be blank.")
        }
        val targetScope = arguments.requireParsed<ParsedStaticArgs.TargetScope>().value
        val ref = ResourceRef.AcpClient(id)
        val owner = context.global.transferResourceScope(ref, targetScope)
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(projectResourceScopeTransferResult(ref, owner)))
    }
}

// --- Environments (5 leaves) ---

private fun CliBusinessLeafRegistryBuilder.registerEnvironmentLeaves() {
    command(CliCommandId.EnvironmentList) { context, _ ->
        // R5: use live-lease authoritative read (G154), not cached G36 flow.
        val rows = projectCliEnvironments(context.global.listEnvironmentsLive())
        CliBusinessOutput.Rendered(cliOperationItemsOutput(CliEnvironmentListRow.serializer(), rows))
    }

    command(CliCommandId.EnvironmentConnect) { context, arguments ->
        val displayName = arguments.option("--name")?.let { raw ->
            try {
                requireNotNull(normalizeOptionalEnvironmentDisplayName(raw))
            } catch (invalid: IllegalArgumentException) {
                throw CliBusinessUsageException(invalid.message ?: "Invalid environment name.")
            }
        }
        val issued = context.global.createEnvironmentConnectCommand(
            EnvironmentConnectRequest(
                displayName = displayName,
                foreground = arguments.flag("--foreground"),
                scope = arguments.requireWriteScope(),
                baseUrlSource = EnvironmentConnectBaseUrlSource.BackendResolved,
            ),
        )
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliEnvironmentConnectOutput.serializer(),
                CliEnvironmentConnectOutput(
                    unixCommand = issued.unixCommand,
                    windowsCommand = issued.windowsCommand,
                    expiresAt = issued.expiresAt.toString(),
                    displayName = issued.displayName,
                    foreground = issued.foreground,
                ),
            ),
        )
    }

    command(CliCommandId.EnvironmentRename) { context, arguments ->
        val currentName = arguments.positionals.getOrNull(0)?.takeIf(String::isNotBlank)
            ?: throw CliBusinessUsageException("Environment name must not be blank.")
        val rawNewName = arguments.positionals.getOrNull(1)
            ?: throw CliBusinessUsageException("New environment name is required.")
        val newName = try {
            requireNotNull(normalizeOptionalEnvironmentDisplayName(rawNewName))
        } catch (invalid: IllegalArgumentException) {
            throw CliBusinessUsageException(invalid.message ?: "Invalid environment name.")
        }
        // R5: authoritative by-name resolution happens once on the server (G61).
        val updated = context.global.renameEnvironmentByName(
            environmentName = currentName,
            displayName = newName,
            scope = arguments.requireWriteScope(),
        )
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliEnvironmentRenameOutput.serializer(),
                CliEnvironmentRenameOutput(envName = updated.displayName, status = updated.status.cliWireName()),
            ),
        )
    }

    command(CliCommandId.EnvironmentRemove) { context, arguments ->
        val targetName = arguments.positionals.singleOrNull()?.takeIf(String::isNotBlank)
            ?: throw CliBusinessUsageException("Environment name must not be blank.")
        // R5: authoritative by-name resolution happens once on the server (G37), returning initial display name.
        val receipt = context.global.revokeEnvironmentByName(
            environmentName = targetName,
            scope = arguments.requireWriteScope(),
        )
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliEnvironmentRemoveOutput.serializer(),
                CliEnvironmentRemoveOutput(envName = receipt.displayName, removed = receipt.removed),
            ),
        )
    }

    command(CliCommandId.EnvironmentTransferScope) { context, arguments ->
        val targetName = arguments.positionals.singleOrNull()?.takeIf(String::isNotBlank)
            ?: throw CliBusinessUsageException("Environment name must not be blank.")
        val targetScope = arguments.requireParsed<ParsedStaticArgs.TargetScope>().value
        // R5: authoritative by-name resolution happens once on the server (G145).
        val receipt = context.global.transferEnvironmentScopeByName(
            environmentName = targetName,
            targetScope = targetScope,
        )
        val encoded = projectResourceScopeTransferResult(receipt.resource, receipt.owner)
        val envName = receipt.selectedEnvironmentName ?: targetName
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(JsonObject(encoded + ("env_name" to JsonPrimitive(envName)))),
        )
    }
}

// --- Notification Hooks (3 leaves) ---

private fun CliBusinessLeafRegistryBuilder.registerHookLeaves() {
    command(CliCommandId.HookList) { context, arguments ->
        val sections = arguments.requireParsed<ParsedStaticArgs.HookList>().sections
        val subjectGlobal = context.subjectGlobal()
        // R5: fetch per-section G136 hooks and live environments in parallel, preserving section order and unknown status.
        val rows = coroutineScope {
            val environmentsDeferred = async { context.global.listEnvironmentsLive() }
            val hooksBySection = sections.map { section ->
                section to async { subjectGlobal.listUserNotificationHooks(section.toUserNotificationHookKind()) }
            }
            val environmentsById = environmentsDeferred.await().associateBy { it.environmentId.value }
            buildList {
                for ((section, deferred) in hooksBySection) {
                    for (hook in deferred.await()) {
                        add(hook.toCliHookRow(section.token, environmentsById))
                    }
                }
            }
        }
        CliBusinessOutput.Rendered(cliOperationItemsOutput(CliHookRow.serializer(), rows))
    }

    command(CliCommandId.HookAdd) { context, arguments ->
        val trimmedName = arguments.requiredOption("--name").trim().takeIf(String::isNotEmpty)
            ?: throw CliBusinessUsageException("Hook name must not be blank.")
        val envName = arguments.requiredOption("--env").takeIf(String::isNotBlank)
            ?: throw CliBusinessUsageException("--env must not be blank.")
        val command = arguments.requiredOption("--command").takeIf(String::isNotBlank)
            ?: throw CliBusinessUsageException("Hook command must not be blank.")
        val section = arguments.requireParsed<ParsedStaticArgs.HookWrite>().section
        // R5: resolve environmentName once on the server in G137 and return the initially selected name.
        val receipt = context.subjectGlobal().saveUserNotificationHookWithReceipt(
            SaveUserNotificationHookRequest(
                kind = section.toUserNotificationHookKind(),
                name = trimmedName,
                environmentId = null,
                command = command,
                enabled = true,
                hookId = null,
                expectedSha256 = null,
                environmentName = envName,
            ),
        )
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliHookMutationResult.serializer(),
                CliHookMutationResult(
                    scope = section.token,
                    name = trimmedName,
                    envName = receipt.selectedEnvironmentName ?: envName,
                ),
            ),
        )
    }

    command(CliCommandId.HookRemove) { context, arguments ->
        val trimmedName = arguments.requiredOption("--name").trim().takeIf(String::isNotEmpty)
            ?: throw CliBusinessUsageException("Hook name must not be blank.")
        val section = arguments.requireParsed<ParsedStaticArgs.HookWrite>().section
        // R5: single-request (kind, name) resolution and deletion on G138; false maps to hook_not_found.
        val removed = context.subjectGlobal().deleteUserNotificationHookByName(
            kind = section.toUserNotificationHookKind(),
            name = trimmedName,
        )
        if (!removed) {
            return@command CliBusinessOutput.Rendered(
                cliOperationFailureOutput(
                    code = "hook_not_found",
                    message = "No ${section.token} hook named '$trimmedName' was found.",
                    phase = "remove",
                    outcome = CliOperationOutcome.Rejected,
                ),
            )
        }
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliHookMutationResult.serializer(),
                CliHookMutationResult(scope = section.token, name = trimmedName, removed = true),
            ),
        )
    }
}

// --- Shared Settings (2 leaves) ---

private fun CliBusinessLeafRegistryBuilder.registerSettingsLeaves() {
    command(CliCommandId.SettingsGet) { context, arguments ->
        val readScope = checkNotNull(CliScope.parse(arguments.option("--scope"), settingsRead = true)) {
            "Missing validated settings read scope."
        }
        val subjectGlobal = context.subjectGlobal()
        val (snapshot, environments) = coroutineScope {
            val snapshotDeferred = async { subjectGlobal.getSharedSettings() }
            val environmentsDeferred = async { context.global.listEnvironmentsLive() }
            snapshotDeferred.await() to environmentsDeferred.await()
        }
        val rendered = when (readScope) {
            CliScope.User -> cliOperationSuccessOutput(
                CliUserSettingsDocument.serializer(),
                projectUserSettings(snapshot, environments),
            )
            CliScope.Tenant -> cliOperationSuccessOutput(
                CliTenantSettingsDocument.serializer(),
                projectTenantSettings(snapshot, environments),
            )
            CliScope.Effective -> cliOperationSuccessOutput(
                CliEffectiveSettingsDocument.serializer(),
                projectEffectiveSettings(snapshot, environments),
            )
        }
        CliBusinessOutput.Rendered(rendered)
    }

    command(CliCommandId.SettingsSet) { context, arguments ->
        val scope = arguments.requireWriteScope()
        val resolvedInput = context.resolveTextSlotForCommand(CliCommandId.SettingsSet, arguments)
        val rawJson = when (val slot = resolvedInput.slot) {
            is CliResolvedTextSlot.InlineText -> slot.text
            is CliResolvedTextSlot.RemoteFileRef -> {
                val fileRef = context.validatedRemoteFileRef(slot.rawPath)
                val subjectGlobal = context.subjectGlobal()
                val savedFromFile = when (scope) {
                    ResourceScope.User -> subjectGlobal.compareAndSetUserSettings(
                        CompareAndSetUserSettingsRequest.fromFile(
                            jsonFile = fileRef,
                            callerHint = context.callerHintOrNull,
                        ),
                    )
                    ResourceScope.Tenant -> subjectGlobal.compareAndSetTenantSettings(
                        CompareAndSetTenantSettingsRequest.fromFile(
                            jsonFile = fileRef,
                            callerHint = context.callerHintOrNull,
                        ),
                    )
                }
                if (savedFromFile == null) {
                    return@command CliBusinessOutput.Rendered(settingsConflictOutput())
                }
                return@command CliBusinessOutput.Rendered(cliOperationSuccessOutput())
            }
            CliResolvedTextSlot.Absent ->
                throw CliBusinessUsageException("Specify exactly one of --json, --file, --stdin.")
        }

        val saved = try {
            when (scope) {
                ResourceScope.User -> {
                    val request = decodeSettingsDocumentOrUsage(
                        CliUserSettingsDocument.serializer(),
                        rawJson,
                        "Invalid user settings JSON.",
                    )
                    if (request.expectedRevision < 0L) {
                        throw CliBusinessUsageException("expectedRevision must be non-negative.")
                    }
                    val subjectGlobal = context.subjectGlobal()
                    val current = subjectGlobal.getSharedSettings()
                    if (request.expectedRevision != current.userRevision) {
                        return@command CliBusinessOutput.Rendered(settingsConflictOutput())
                    }
                    val environments = context.global.listEnvironmentsLive()
                    val casRequest = resolveUserSettingsUpdate(request, current, environments)
                        ?: return@command CliBusinessOutput.Rendered(settingsConflictOutput())
                    subjectGlobal.compareAndSetUserSettings(casRequest)
                }
                ResourceScope.Tenant -> {
                    val request = decodeSettingsDocumentOrUsage(
                        CliTenantSettingsDocument.serializer(),
                        rawJson,
                        "Invalid tenant settings JSON.",
                    )
                    if (request.expectedRevision < 0L) {
                        throw CliBusinessUsageException("expectedRevision must be non-negative.")
                    }
                    val subjectGlobal = context.subjectGlobal()
                    val current = subjectGlobal.getSharedSettings()
                    if (request.expectedRevision != current.tenantRevision) {
                        return@command CliBusinessOutput.Rendered(settingsConflictOutput())
                    }
                    val environments = context.global.listEnvironmentsLive()
                    val casRequest = resolveTenantSettingsUpdate(request, current, environments)
                        ?: return@command CliBusinessOutput.Rendered(settingsConflictOutput())
                    subjectGlobal.compareAndSetTenantSettings(casRequest)
                }
            }
        } catch (rejected: CliSettingsEditRejected) {
            return@command CliBusinessOutput.Rendered(
                cliOperationFailureOutput(
                    code = rejected.code,
                    message = rejected.message,
                    phase = "settings",
                    outcome = CliOperationOutcome.Rejected,
                    statusCode = rejected.statusCode,
                ),
            )
        }
        if (saved == null) {
            return@command CliBusinessOutput.Rendered(settingsConflictOutput())
        }
        CliBusinessOutput.Rendered(cliOperationSuccessOutput())
    }
}

// --- Local helpers ---

private fun CliBusinessLeafContext.validatedRemoteFileRef(rawPath: String): RemoteFileRef {
    if (rawPath.isBlank() || '\u0000' in rawPath) {
        throw CliBusinessUsageException("Invalid --file path.")
    }
    val safeCallerCwd = workingDirectory?.takeIf { it.isNotBlank() && '\u0000' !in it }
    return if (safeCallerCwd == workingDirectory?.takeIf(String::isNotBlank)) {
        remoteFileRef(rawPath)
    } else {
        RemoteFileRef(path = rawPath, environment = null, callerCwd = safeCallerCwd)
    }
}

private fun CliArguments.requiredOption(name: String): String =
    checkNotNull(option(name)) { "Missing validated required option '$name'." }

private fun CliArguments.requireWriteScope(): ResourceScope =
    checkNotNull(writeScopeOrNull) { "Missing validated write scope." }

private inline fun <reified T : ParsedStaticArgs> CliArguments.requireParsed(): T =
    parsed as? T ?: error("Unexpected parsed arguments ${parsed::class.simpleName} for ${T::class.simpleName}.")

private fun CliHookSection.toUserNotificationHookKind(): UserNotificationHookKind = when (this) {
    CliHookSection.Backend -> UserNotificationHookKind.Notification
    CliHookSection.Frontend -> UserNotificationHookKind.TuiLocalError
}

private fun UserNotificationHook.toCliHookRow(
    scope: String,
    environmentsById: Map<String, EnvironmentDescriptor>,
): CliHookRow {
    val env = environmentsById[environmentId]
    return CliHookRow(
        scope = scope,
        name = name,
        envName = env?.displayName,
        envStatus = env?.status?.cliWireName() ?: "unknown",
        enabled = enabled,
        command = command,
    )
}

private fun <T> decodeSettingsDocumentOrUsage(
    serializer: DeserializationStrategy<T>,
    raw: String,
    fallbackMessage: String,
): T = try {
    decodeCliSettingsDocument(serializer, raw, fallbackMessage)
} catch (invalid: CliSettingsFormatException) {
    throw CliBusinessUsageException(invalid.message ?: fallbackMessage)
}

private fun settingsConflictOutput(): CliRenderedOutput = cliOperationFailureOutput(
    code = "settings_conflict",
    message = "Settings changed. Read the layer again before retrying.",
    phase = "settings",
    outcome = CliOperationOutcome.Rejected,
    statusCode = HttpConflictStatusCode,
)

private fun renderAcpPostSaveProbeFailure(
    clientId: String,
    failure: BusinessCallException,
    probeDetails: List<CliOperationErrorDetail>,
    token: String,
): CliRenderedOutput {
    val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
    if (reported != null) {
        val detail = extractReportedMessage(reported, failure, token)
        val suffix = detail?.let { ": $it" }.orEmpty()
        val outcome = if (reported.effect == BusinessEffect.NotApplied || reported.effect == BusinessEffect.Partial) {
            CliOperationOutcome.Failed
        } else {
            CliOperationOutcome.Unknown
        }
        val structuredTarget = decodeTargetRejectionDetail(reported)
        val code = structuredTarget?.reason?.name?.toLowerSnakeCase()
            ?: reported.code.cliOperationErrorCode()
        return cliOperationFailureOutput(
            code = code,
            message = "ACP client '$clientId' was saved, but probing failed$suffix",
            phase = "probe",
            outcome = outcome,
            details = probeDetails,
            statusCode = reported.code.status,
        )
    }
    return when (failure.failure) {
        BusinessCallFailure.NotSent -> {
            val detail = failure.cliDiagnostic(token).ifBlank { "Request could not be sent." }
            cliOperationFailureOutput(
                code = "not_sent",
                message = "ACP client '$clientId' was saved, but probing failed: $detail",
                phase = "probe",
                outcome = CliOperationOutcome.Failed,
                details = probeDetails,
                statusCode = HttpServiceUnavailableStatusCode,
            )
        }
        BusinessCallFailure.Unconfirmed -> {
            val detail = failure.cliDiagnostic(token).ifBlank { "Request outcome could not be confirmed." }
            cliOperationFailureOutput(
                code = failure.reportedError?.code?.cliOperationErrorCode() ?: "unconfirmed",
                message = "ACP client '$clientId' was saved, but probing failed: $detail " +
                    "The probe outcome is unknown; the command was not replayed.",
                phase = "probe",
                outcome = CliOperationOutcome.Unknown,
                details = probeDetails,
                statusCode = failure.reportedError?.code?.status ?: HttpServiceUnavailableStatusCode,
            )
        }
        BusinessCallFailure.Transient -> {
            val detail = failure.cliDiagnostic(token).ifBlank { "Cloud backend connection was interrupted." }
            cliOperationFailureOutput(
                code = failure.reportedError?.code?.cliOperationErrorCode() ?: "unavailable",
                message = "ACP client '$clientId' was saved, but probing failed: $detail",
                phase = "probe",
                outcome = CliOperationOutcome.Unknown,
                details = probeDetails,
                statusCode = failure.reportedError?.code?.status ?: HttpServiceUnavailableStatusCode,
            )
        }
        is BusinessCallFailure.Reported -> error("Handled above.")
    }
}

private fun decodeTargetRejectionDetail(error: BusinessError): BusinessRejectionDetail.Target? {
    if (error.code != BusinessErrorCode.TARGET_REJECTED) return null
    val raw = error.details?.toString() ?: return null
    return try {
        BusinessJson.decode(BusinessRejectionDetail.serializer(), raw) as? BusinessRejectionDetail.Target
    } catch (_: Exception) {
        null
    }
}

private fun extractReportedMessage(
    error: BusinessError,
    failure: BusinessCallException,
    token: String,
): String? {
    val obj = error.details as? JsonObject
    fun stringField(name: String): String? =
        (obj?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)

    val message = stringField("message")
    val cause = stringField("cause")
    val combined = when {
        message != null && cause != null && cause !in message -> "$message; $cause"
        message != null -> message
        else -> failure.detail?.trim()?.takeIf(String::isNotEmpty)
    }
    return combined?.redactCliDiagnostic(listOf(token))
}

private fun String.toLowerSnakeCase(): String = buildString(length + 4) {
    for ((index, ch) in this@toLowerSnakeCase.withIndex()) {
        if (ch.isUpperCase() && index > 0) append('_')
        append(ch.lowercaseChar())
    }
}
