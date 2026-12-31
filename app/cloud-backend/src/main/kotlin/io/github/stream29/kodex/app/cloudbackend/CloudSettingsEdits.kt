package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.app.backend.persistence.SaveUserNotificationHookOutcome
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessStringPrefix
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.HookListFrame
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookReceipt
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookRequest
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal fun CloudBusinessRoutes.registerSettingsDomains(
    admission: CloudAdmission,
    unified: PostgresUnifiedSettingsStore,
    hooks: PostgresUserNotificationHookStore,
    inventory: EnvironmentInventory? = null,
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
        hookListFrames(b.kind, snapshot)
    }
    unary(G.saveUserNotificationHook) { _, b ->
        admission.run { executeUserNotificationHookSaveWithReceipt(hooks, identity.user, b) }
    }
    unary(G.deleteUserNotificationHook) { _, b ->
        executeUserNotificationHookDelete(admission, hooks, identity.user, b)
    }
}

internal suspend fun executeUserNotificationHookDelete(
    admission: CloudAdmission,
    hooks: PostgresUserNotificationHookStore,
    caller: UserContext,
    request: BusinessRequests.DeleteHook,
): Boolean {
    val explicitId = request.hookId
    return if (explicitId != null) {
        if ('\u0000' in explicitId) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "hookId", phase = "remove")
        }
        admission.run { hooks.delete(caller, explicitId) }
    } else {
        val kind = checkNotNull(request.kind)
        val name = checkNotNull(request.name)
        if ('\u0000' in name) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "name", phase = "remove")
        }
        admission.run { hooks.deleteByName(caller, kind, name) }
    }
}

internal suspend fun executeUserNotificationHookSaveWithReceipt(
    hooks: PostgresUserNotificationHookStore,
    caller: UserContext,
    request: SaveUserNotificationHookRequest,
): SaveUserNotificationHookReceipt {
    if (request.name.isBlank() || '\u0000' in request.name) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "name", phase = "save")
    }
    if (request.command.isBlank() || '\u0000' in request.command) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "command", phase = "save")
    }
    val requestedName = request.environmentName
    if (requestedName != null && '\u0000' in requestedName) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidArguments,
            field = "environmentName",
            phase = "resolve_environment",
        )
    }
    return when (val outcome = settingsOutcome(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY) {
        hooks.saveOutcome(caller, request)
    }) {
        is SaveUserNotificationHookOutcome.Saved -> outcome.receipt
        is SaveUserNotificationHookOutcome.EnvironmentRejected -> {
            resolveAuthoritativeEnvironmentMatch(outcome.match, phase = "resolve_environment")
            error("Expected rejected environment match for '${request.environmentName}'.")
        }
    }
}

internal inline fun <T> settingsOutcome(
    invalid: BusinessErrorCode = BusinessErrorCode.INVALID_SETTINGS,
    call: () -> T,
): T = try {
    call()
} catch (failure: IllegalArgumentException) {
    val classified = classifyGlobalIllegalArgument(failure)
    if (classified !== failure) throw classified
    rejectBusiness(invalid)
} catch (failure: PostgresFailure) {
    if (failure.kind != PostgresErrorKind.UniqueViolation) throw failure
    rejectBusiness(BusinessErrorCode.RESOURCE_NAME_CONFLICT)
}

private suspend fun String.boundedJsonPrefix(start: Int, byteBudget: Long): BusinessStringPrefix {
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

private fun hookListFrames(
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
                val part = rowJson.boundedJsonPrefix(start, partBudget)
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
