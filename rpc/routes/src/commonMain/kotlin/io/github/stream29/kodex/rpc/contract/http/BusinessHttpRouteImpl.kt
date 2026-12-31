package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.backend.http.BusinessDecimal
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.backend.http.isBusinessOpaqueReference
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.AgentTargetToken
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookRequest
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

public actual val BusinessHttpRoute<*, *, *>.requiresExpectedSubject: Boolean
    get() = this === GlobalBusinessRoutes.getSharedSettings || this === GlobalBusinessRoutes.getSharedSettingsFlow ||
        this === GlobalBusinessRoutes.compareAndSetUserSettings || this === GlobalBusinessRoutes.compareAndSetTenantSettings ||
        this === GlobalBusinessRoutes.listUserNotificationHooks || this === GlobalBusinessRoutes.saveUserNotificationHook ||
        this === GlobalBusinessRoutes.deleteUserNotificationHook ||
        this === GlobalBusinessRoutes.accountEmail || this === GlobalBusinessRoutes.sendAccountEmailCode ||
        this === GlobalBusinessRoutes.confirmAccountEmail ||
        this === AgentBusinessRoutes.snapshot || this === AgentBusinessRoutes.history ||
        this === AgentBusinessRoutes.contextSources

public actual val BusinessHttpRoute<*, *, *>.isWriteWait: Boolean
    get() = method == BusinessHttpMethod.POST &&
        response == BusinessHttpResponse.Snapshot &&
        recovery == BusinessRecovery.NeverReplay

public actual val BusinessHttpRoute<*, *, *>.awaitsFirstSnapshot: Boolean
    get() = this === StatelessAgentRoutes.streamingContent ||
        this === GlobalBusinessRoutes.listUserNotificationHooks ||
        (response == BusinessHttpResponse.Snapshot && recovery == BusinessRecovery.RefreshSnapshot)

public actual val BusinessHttpRoute<*, *, *>.requiresCommandNonce: Boolean
    get() = recovery == BusinessRecovery.NeverReplay ||
        this === StatelessAgentRoutes.submit ||
        this === StatelessAgentRoutes.switchLlm ||
        this === StatelessAgentRoutes.revertTo ||
        this === StatelessAgentRoutes.commitProgress

public actual fun encodeExpectedSubject(backendInstanceId: String, userId: UserId, tenantId: TenantId): String =
    listOf(backendInstanceId, userId.value, tenantId.value).joinToString("") { field ->
        val encoded = Base64.UrlSafe.encode(field.encodeToByteArray(throwOnInvalidSequence = true))
        "${encoded.length}:$encoded"
    }

// `,"hookId":null` (14 bytes) can be omitted by legacy create requests; `\f` (2) encodes as `\u000c` (6).
private const val HookNullIdMemberBytes: Long = 14L
private const val HookFormFeedExpansionBytes: Long = 4L

public actual fun <B> BusinessHttpRoute<*, B, *>.requestBytesFor(body: B?): Int {
    if (requestSerializer == null) return 0
    val base = budget.requestBytes
    if (this !== GlobalBusinessRoutes.saveUserNotificationHook) return base
    val isEdit = body == null || (body as? SaveUserNotificationHookRequest)?.hookId != null
    return if (isEdit) base * 3 else base
}

public actual fun <B> BusinessHttpRoute<*, B, *>.acceptsRequestBytes(body: B, bytes: UInt): Boolean {
    if (bytes > requestBytesFor(body).toUInt()) return false
    if (this !== GlobalBusinessRoutes.saveUserNotificationHook) return true
    val limit = budget.requestBytes
    if (bytes <= limit.toUInt()) return true
    val hook = body as? SaveUserNotificationHookRequest ?: return false
    if (hook.hookId == null) return false
    val serializer = requestSerializer ?: return false
    @Suppress("UNCHECKED_CAST")
    val createForm = hook.copy(hookId = null, expectedSha256 = null, enabled = true) as B
    val canonicalBytes = BusinessUtf8.byteCount(BusinessJson.encode(serializer, createForm)).toLong()
    val formFeedCount = hook.name.countFormFeeds() + hook.environmentId.orEmpty().countFormFeeds() + hook.command.countFormFeeds()
    val shortestCreateBytes = canonicalBytes - HookNullIdMemberBytes - formFeedCount * HookFormFeedExpansionBytes
    return shortestCreateBytes <= limit.toLong()
}

private fun String.countFormFeeds(): Long {
    var count = 0L
    for (ch in this) if (ch == '\u000c') count++
    return count
}

public actual fun <P> BusinessUrl<P>.decode(path: Map<String, List<String>>, query: Map<String, List<String>>): P {
    val fields = urlFields(this.path, path) + urlFields(this.query, query)
    val json = if (fields.isEmpty()) "{}" else JsonObject(fields).toString()
    return BusinessJson.decode(serializer, json)
}

private fun urlFields(
    expected: List<BusinessUrlField>, actual: Map<String, List<String>>,
): Map<String, JsonPrimitive> {
    if (actual.keys != expected.map { it.name }.toSet()) invalidUrl()
    return expected.associate { field ->
        val raw = actual.getValue(field.name).singleOrNull() ?: invalidUrl()
        val scalar = when (field.token) {
            BusinessToken.Int -> JsonPrimitive(BusinessDecimal.intOrNull(raw) ?: invalidUrl())
            BusinessToken.AgentId ->
                JsonPrimitive(BusinessDecimal.intOrNull(raw)?.takeIf { it >= 0 } ?: invalidUrl())
            BusinessToken.AgentIdOrSelf -> JsonPrimitive(
                raw.takeIf { it == AgentTargetToken.SelfLiteral || BusinessDecimal.intOrNull(it)?.let { id -> id >= 0 } == true }
                    ?: invalidUrl(),
            )
            BusinessToken.AskId ->
                JsonPrimitive(BusinessDecimal.longOrNull(raw)?.takeIf { it >= 0L }?.toString() ?: invalidUrl())
            BusinessToken.ProviderId, BusinessToken.EnvironmentId ->
                JsonPrimitive(raw.takeIf { it.isNotBlank() && it.length <= 128 && it.all { ch -> ch in '!'..'~' } } ?: invalidUrl())
            BusinessToken.Long -> JsonPrimitive(BusinessDecimal.longOrNull(raw)?.toString() ?: invalidUrl())
            BusinessToken.ULong -> JsonPrimitive(BusinessDecimal.ulongOrNull(raw)?.toString() ?: invalidUrl())
            BusinessToken.Opaque128 -> JsonPrimitive(raw.takeIf(::isBusinessOpaqueReference) ?: invalidUrl())
            BusinessToken.TerminalRef -> JsonPrimitive(raw.takeIf { ScriptRunRef.isValid(it) } ?: invalidUrl())
        }
        field.name to scalar
    }
}

public actual fun <P> BusinessUrl<P>.encode(parameters: P): BusinessUrlValues {
    if (path.isEmpty() && query.isEmpty()) return BusinessUrlValues(emptyMap(), emptyMap())
    val obj = BusinessJson.decode(JsonObject.serializer(), BusinessJson.encode(serializer, parameters))
    fun tokens(fields: List<BusinessUrlField>) = fields.associate { field ->
        field.name to ((obj[field.name] as? JsonPrimitive)?.content ?: invalidUrl())
    }
    return BusinessUrlValues(tokens(path), tokens(query))
}

private fun invalidUrl(): Nothing = throw SerializationException("Invalid business route parameters")

public actual fun <P, B, R> BusinessHttpRoute<P, B, R>.encodeValue(value: R): String = when (response) {
    BusinessHttpResponse.NoContent -> error("No content for this route")
    else -> BusinessJson.encode(responseSerializer, value)
}

public actual fun <P, B, R> BusinessHttpRoute<P, B, R>.decodeValue(bytes: ByteArray): R = when (response) {
    BusinessHttpResponse.NoContent -> error("No content for this route")
    else -> BusinessJson.decode(responseSerializer, bytes)
}
