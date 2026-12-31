package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessStringPrefix
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.cli.contract.CliSettingsEditRejected
import io.github.stream29.kodex.cli.contract.CliSettingsFormatException
import io.github.stream29.kodex.cli.contract.CliTenantSettingsDocument
import io.github.stream29.kodex.cli.contract.CliUserSettingsDocument
import io.github.stream29.kodex.cli.contract.decodeCliSettingsDocument
import io.github.stream29.kodex.cli.contract.resolveTenantSettingsUpdate
import io.github.stream29.kodex.cli.contract.resolveUserSettingsUpdate
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.HookListFrame
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookReceipt
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookRequest
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Registers shared settings and notification-hook routes (`G132`–`G138`) with `G134`/`G135`
 * post-authorization VFS `jsonFile` evaluation, `G137` single-transaction by-name hook save
 * ([SaveUserNotificationHookReceipt]), and `G138` single-transaction `(kind, name)` hook delete.
 *
 * Keeps trailing [environmentBridge] optional so existing 4-argument callers compile until
 * `CloudGlobalBusinessRoutes.kt:112` forwards `environmentBridge`.
 */
internal fun CloudBusinessRoutes.registerCliSettingsDomains(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    hooks: PostgresUserNotificationHookStore,
    inventory: EnvironmentInventory,
    environmentBridge: CloudEnvironmentRuntimeBridge? = null,
) {
    unary(G.getSharedSettings) { _, _ -> admission.read { unified.read(identity.user) } }
    stream(G.getSharedSettingsFlow) { _, _ ->
        val caller = identity.user
        // The two revisions can change on any replica, including via CLI writes.
        flow {
            var seen: Pair<Long, Long>? = null
            while (true) {
                admission.read { unified.readIfChanged(caller, seen) }?.let { snapshot ->
                    emit(snapshot)
                    seen = snapshot.userRevision to snapshot.tenantRevision
                }
                delay(2.seconds)
            }
        }
    }
    unary(G.compareAndSetUserSettings) { _, b ->
        handleCompareAndSetUserSettings(admission, unified, inventory, environmentBridge, b)
    }
    unary(G.compareAndSetTenantSettings) { _, b ->
        handleCompareAndSetTenantSettings(admission, unified, inventory, environmentBridge, b)
    }
    stream(G.listUserNotificationHooks) { _, b ->
        val snapshot = admission.read { hooks.list(identity.user, b.kind) }
        streamUserNotificationHookFrames(b.kind, snapshot)
    }
    unary(G.saveUserNotificationHook) { _, b ->
        handleSaveUserNotificationHook(admission, hooks, inventory, b)
    }
    unary(G.deleteUserNotificationHook) { _, b ->
        handleDeleteUserNotificationHook(admission, hooks, b)
    }
}

internal suspend fun CloudBusinessCall.handleCompareAndSetUserSettings(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    inventory: EnvironmentInventory? = null,
    environmentBridge: CloudEnvironmentRuntimeBridge? = null,
    body: CompareAndSetUserSettingsRequest,
): SharedSettingsSnapshot? {
    val jsonFile = body.jsonFile
    if (jsonFile != null) {
        identity.user.requireWriteOwner(ResourceScope.User)
        val bridge = environmentBridge
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Daemon file access is unavailable.")
        val resolvedInventory = inventory
            ?: bridge.currentHub()?.channel?.inventory
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Environment inventory is unavailable.")
        return handleCompareAndSetUserSettingsFromFile(
            admission = admission,
            unified = unified,
            inventory = resolvedInventory,
            environmentBridge = bridge,
            jsonFile = jsonFile,
        )
    }
    return applyInlineUserSettingsCas(admission, unified, body)
}

internal suspend fun CloudBusinessCall.handleCompareAndSetTenantSettings(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    inventory: EnvironmentInventory? = null,
    environmentBridge: CloudEnvironmentRuntimeBridge? = null,
    body: CompareAndSetTenantSettingsRequest,
): SharedSettingsSnapshot? {
    identity.user.requireWriteOwner(ResourceScope.Tenant)
    val jsonFile = body.jsonFile
    if (jsonFile != null) {
        val bridge = environmentBridge
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Daemon file access is unavailable.")
        val resolvedInventory = inventory
            ?: bridge.currentHub()?.channel?.inventory
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Environment inventory is unavailable.")
        return handleCompareAndSetTenantSettingsFromFile(
            admission = admission,
            unified = unified,
            inventory = resolvedInventory,
            environmentBridge = bridge,
            jsonFile = jsonFile,
        )
    }
    return applyInlineTenantSettingsCas(admission, unified, body)
}

private suspend fun CloudBusinessCall.applyInlineUserSettingsCas(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    body: CompareAndSetUserSettingsRequest,
): SharedSettingsSnapshot? = admission.run {
    settingsOutcome {
        unified.compareAndSetUser(
            identity.user,
            checkNotNull(body.expectedRevision),
            checkNotNull(body.patch),
            checkNotNull(body.rejectedTenantContextDirs),
            checkNotNull(body.userCustomContextDirs),
        )
    }
}

private suspend fun CloudBusinessCall.applyInlineTenantSettingsCas(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    body: CompareAndSetTenantSettingsRequest,
): SharedSettingsSnapshot? = admission.run {
    settingsOutcome {
        unified.compareAndSetTenant(
            identity.user,
            checkNotNull(body.expectedRevision),
            checkNotNull(body.patch),
            checkNotNull(body.tenantContextDirs),
        )
    }
}

/**
 * Evaluates a remote user settings JSON file (`G134` [CompareAndSetUserSettingsRequest.jsonFile])
 * strictly after write-scope authorization, preserving CAS revision conflicts without mutating the
 * requested revision. `callerHint` never grants file-source privileges.
 */
internal suspend fun CloudBusinessCall.handleCompareAndSetUserSettingsFromFile(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    inventory: EnvironmentInventory,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    jsonFile: RemoteFileRef,
): SharedSettingsSnapshot? {
    identity.user.requireWriteOwner(ResourceScope.User)
    val raw = readRemoteFileText(
        file = jsonFile,
        field = "jsonFile",
        phase = "settings",
        admission = admission,
        environmentBridge = environmentBridge,
    )
    val document = try {
        decodeCliSettingsDocument(CliUserSettingsDocument.serializer(), raw, "Invalid user settings JSON.")
    } catch (failure: CliSettingsFormatException) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidJsonPayload,
            field = "jsonFile",
            phase = "settings",
            cause = failure,
        )
    }
    if (document.expectedRevision < 0L) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidArguments,
            field = "expectedRevision",
            phase = "settings",
        )
    }
    val current = admission.read { unified.read(identity.user) }
    if (document.expectedRevision != current.userRevision) return null
    val environments = admission.read { inventory.snapshot(identity.user) }
    val resolved = try {
        resolveUserSettingsUpdate(document, current, environments)
    } catch (rejected: CliSettingsEditRejected) {
        rejectSettingsEdit(rejected)
    } ?: return null
    verifyCredentialBeforeWrite()
    return applyInlineUserSettingsCas(admission, unified, resolved)
}

private fun rejectSettingsEdit(rejected: CliSettingsEditRejected): Nothing = when (rejected.code) {
    "unknown_environment" -> rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = "settings")
    "ambiguous_environment_name" -> rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousEnvironment, phase = "settings")
    "invalid_directory" -> rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, rejected.message, rejected)
    else -> rejectBusiness(BusinessErrorCode.INVALID_SETTINGS, rejected.message, rejected)
}

/**
 * Evaluates a remote tenant settings JSON file (`G135` [CompareAndSetTenantSettingsRequest.jsonFile])
 * strictly after `ResourceScope.Tenant` write authorization so non-managers never read daemon files
 * before rejection. `callerHint` never grants file-source privileges.
 */
internal suspend fun CloudBusinessCall.handleCompareAndSetTenantSettingsFromFile(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    inventory: EnvironmentInventory,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    jsonFile: RemoteFileRef,
): SharedSettingsSnapshot? {
    identity.user.requireWriteOwner(ResourceScope.Tenant)
    val raw = readRemoteFileText(
        file = jsonFile,
        field = "jsonFile",
        phase = "settings",
        admission = admission,
        environmentBridge = environmentBridge,
    )
    val document = try {
        decodeCliSettingsDocument(CliTenantSettingsDocument.serializer(), raw, "Invalid tenant settings JSON.")
    } catch (failure: CliSettingsFormatException) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidJsonPayload,
            field = "jsonFile",
            phase = "settings",
            cause = failure,
        )
    }
    if (document.expectedRevision < 0L) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidArguments,
            field = "expectedRevision",
            phase = "settings",
        )
    }
    val current = admission.read { unified.read(identity.user) }
    if (document.expectedRevision != current.tenantRevision) return null
    val environments = admission.read { inventory.snapshot(identity.user) }
    val resolved = try {
        resolveTenantSettingsUpdate(document, current, environments)
    } catch (rejected: CliSettingsEditRejected) {
        rejectSettingsEdit(rejected)
    } ?: return null
    verifyCredentialBeforeWrite()
    return applyInlineTenantSettingsCas(admission, unified, resolved)
}

/**
 * Authoritative `G137` (`saveUserNotificationHook`) handler delegating to the single-transaction
 * store path (`PostgresUserNotificationHookStore.saveOutcome`) for both ID-bound creates/edits and
 * by-name creates without double name resolution.
 */
@Suppress("UNUSED_PARAMETER")
internal suspend fun CloudBusinessCall.handleSaveUserNotificationHook(
    admission: CloudAdmission,
    hooks: PostgresUserNotificationHookStore,
    inventory: EnvironmentInventory,
    request: SaveUserNotificationHookRequest,
): SaveUserNotificationHookReceipt = admission.run {
    executeUserNotificationHookSaveWithReceipt(hooks, identity.user, request)
}

/**
 * Authoritative `G138` (`deleteUserNotificationHook`) handler supporting direct `hookId` deletion
 * and single-transaction `(kind, name)` lookup followed by original ID deletion (`false` signals
 * `hook_not_found`).
 */
internal suspend fun CloudBusinessCall.handleDeleteUserNotificationHook(
    admission: CloudAdmission,
    hooks: PostgresUserNotificationHookStore,
    request: BusinessRequests.DeleteHook,
): Boolean = executeUserNotificationHookDelete(admission, hooks, identity.user, request)

private suspend fun String.boundedHookJsonPrefix(start: Int, byteBudget: Long): BusinessStringPrefix {
    val context = currentCoroutineContext()
    var end = start
    var bytes = 0L
    while (end < length && bytes < byteBudget) {
        context.ensureActive()
        val part = BusinessJson.stringPrefix(this, end, minOf(64 * 1024L, byteBudget - bytes))
        if (part.endExclusive == end) break
        end = part.endExclusive
        bytes += part.bytes
    }
    context.ensureActive()
    return BusinessStringPrefix(end, bytes)
}

private fun streamUserNotificationHookFrames(
    kind: UserNotificationHookKind,
    snapshot: List<UserNotificationHook>,
): Flow<HookListFrame> = flow {
    val context = currentCoroutineContext()
    context.ensureActive()
    if (snapshot.isEmpty()) {
        emit(HookListFrame.End(0))
        return@flow
    }
    val route = G.listUserNotificationHooks
    val event = checkNotNull(route.response.event)
    val maxFrameBytes = route.budget.responseBytes.toLong()
    val sampleRow = UserNotificationHook(
        hookId = "a",
        kind = kind,
        name = "a",
        environmentId = "a",
        command = "a",
        enabled = true,
    )
    val sampleRowBytes = BusinessJson.encode(UserNotificationHook.serializer(), sampleRow)
        .encodeToByteArray().size.toLong()
    val rowsShellBytes = BusinessSse.frame(
        event,
        route.responseSerializer,
        HookListFrame.Rows(listOf(sampleRow)),
    ).encodeToByteArray().size.toLong() - sampleRowBytes
    val rowsBudget = maxFrameBytes - rowsShellBytes
    check(rowsBudget >= 0L) { "Hook list rows frame budget exhausted." }
    val partShellBytes = maxOf(
        BusinessSse.frame(event, route.responseSerializer, HookListFrame.Part("a", last = false))
            .encodeToByteArray().size.toLong() - 1L,
        BusinessSse.frame(event, route.responseSerializer, HookListFrame.Part("a", last = true))
            .encodeToByteArray().size.toLong() - 1L,
    )
    val partBudget = maxFrameBytes - partShellBytes
    check(partBudget > 0L) { "Hook list part frame budget exhausted." }

    var batch = mutableListOf<UserNotificationHook>()
    var usedBytes = rowsShellBytes
    for (hook in snapshot) {
        context.ensureActive()
        val rowJson = BusinessJson.encode(UserNotificationHook.serializer(), hook)
        val rowBytes = rowJson.encodeToByteArray().size.toLong()
        if (rowBytes > rowsBudget) {
            if (batch.isNotEmpty()) {
                emit(HookListFrame.Rows(batch))
                batch = mutableListOf()
                usedBytes = rowsShellBytes
            }
            var start = 0
            while (start < rowJson.length) {
                context.ensureActive()
                val part = rowJson.boundedHookJsonPrefix(start, partBudget)
                check(part.endExclusive > start) { "Hook list part frame made no progress." }
                val end = part.endExclusive
                emit(HookListFrame.Part(rowJson.substring(start, end), last = end == rowJson.length))
                start = end
            }
            continue
        }
        if (batch.isNotEmpty() && usedBytes + 1L + rowBytes > maxFrameBytes) {
            emit(HookListFrame.Rows(batch))
            batch = mutableListOf()
            usedBytes = rowsShellBytes
        }
        usedBytes += if (batch.isEmpty()) rowBytes else 1L + rowBytes
        batch += hook
    }
    context.ensureActive()
    if (batch.isNotEmpty()) emit(HookListFrame.Rows(batch))
    context.ensureActive()
    emit(HookListFrame.End(snapshot.size))
}
