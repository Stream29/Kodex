package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.backend.http.BusinessDecimal
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.isBusinessOpaqueReference
import io.github.stream29.kodex.rpc.models.AgentSqlResultJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

public actual fun BusinessPolicy.authorizationFor(caller: BusinessCaller): BusinessAuthorization = when (caller) {
    BusinessCaller.Unauthenticated -> BusinessAuthorization.Unauthenticated
    BusinessCaller.EnvironmentAgent -> BusinessAuthorization.Forbidden
    BusinessCaller.OperatorBearer -> BusinessAuthorization.Allowed
    BusinessCaller.OperatorCookie -> if (this == BusinessPolicy.OperatorBearerSqlOnly || this == BusinessPolicy.AgentCliAllowedAcpSql)
        BusinessAuthorization.SqlRequiresOperatorBearer else BusinessAuthorization.Allowed
    BusinessCaller.AgentCli -> when (this) {
        BusinessPolicy.OperatorOnly, BusinessPolicy.OperatorBearerSqlOnly, BusinessPolicy.AcpCliOwnSessionScoped ->
            BusinessAuthorization.Forbidden
        BusinessPolicy.AgentCliAllowedReadOnly,
        BusinessPolicy.AgentCliAllowedMcp,
        BusinessPolicy.AgentCliAllowedEnvironmentConnect,
        BusinessPolicy.AgentCliAllowedEnvironmentTerminal,
        BusinessPolicy.AgentCliAllowedAcpSession,
        BusinessPolicy.AgentCliAllowedAcpSql,
        BusinessPolicy.AuthenticatedOperatorOrCli,
        BusinessPolicy.CliAllowedEventAwait,
        -> BusinessAuthorization.Allowed
        BusinessPolicy.AgentCliOwnAgentScoped, BusinessPolicy.CliOwnScheduleTargetScoped -> BusinessAuthorization.CheckBoundAgent
    }
    BusinessCaller.AcpCli -> when (this) {
        BusinessPolicy.AgentCliAllowedReadOnly,
        BusinessPolicy.AgentCliAllowedMcp,
        BusinessPolicy.AgentCliAllowedEnvironmentTerminal,
        BusinessPolicy.AgentCliAllowedAcpSession,
        BusinessPolicy.AgentCliAllowedAcpSql,
        BusinessPolicy.AuthenticatedOperatorOrCli,
        BusinessPolicy.CliAllowedEventAwait,
        -> BusinessAuthorization.Allowed
        BusinessPolicy.AcpCliOwnSessionScoped, BusinessPolicy.CliOwnScheduleTargetScoped ->
            BusinessAuthorization.CheckBoundAcpSession
        BusinessPolicy.OperatorOnly,
        BusinessPolicy.OperatorBearerSqlOnly,
        BusinessPolicy.AgentCliAllowedEnvironmentConnect,
        BusinessPolicy.AgentCliOwnAgentScoped,
        -> BusinessAuthorization.Forbidden
    }
}

public actual fun BusinessHttpRoute<*, *, *>.authorizationFor(caller: BusinessCaller): BusinessAuthorization {
    if (caller == BusinessCaller.AcpCli) {
        // The legacy Agent CLI groups include capabilities not delegated to ACP processes.
        val authorized = when (policy) {
            BusinessPolicy.AgentCliAllowedReadOnly ->
                this === GlobalBusinessRoutes.getEnvironments || this === GlobalBusinessRoutes.getEnvironmentsFlow
            BusinessPolicy.AgentCliAllowedAcpSession -> this in acpCliSessionRoutes
            else -> true
        }
        if (!authorized) return BusinessAuthorization.Forbidden
    }
    return policy.authorizationFor(caller)
}

private val acpCliSessionRoutes: Set<BusinessHttpRoute<*, *, *>> by lazy {
    AcpBusinessRoutes.run {
        setOf(
            listEnvironments, listConfigs, listSessions, spawnSession, getSession, readEvents, streamSession,
            submitPrompt, stopSession, setSessionConfig, renameSession, setArchived, deleteSession,
        )
    }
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
            BusinessToken.AgentId, BusinessToken.AskId ->
                JsonPrimitive(BusinessDecimal.intOrNull(raw)?.takeIf { it >= 0 } ?: invalidUrl())
            BusinessToken.AcpSessionId ->
                JsonPrimitive(BusinessDecimal.intOrNull(raw)?.takeIf { it >= 1 } ?: invalidUrl())
            BusinessToken.UInt -> {
                if (BusinessDecimal.uintOrNull(raw) == null) invalidUrl()
                // JsonObject is turned directly into validated text, not into a JavaScript Number.
                JsonPrimitive(BusinessDecimal.longOrNull(raw) ?: invalidUrl())
            }
            BusinessToken.Long -> JsonPrimitive(BusinessDecimal.longOrNull(raw)?.toString() ?: invalidUrl())
            BusinessToken.ULong -> JsonPrimitive(BusinessDecimal.ulongOrNull(raw)?.toString() ?: invalidUrl())
            BusinessToken.Boolean -> JsonPrimitive(raw.toBooleanStrictOrNull() ?: invalidUrl())
            BusinessToken.Opaque128 -> JsonPrimitive(raw.takeIf(::isBusinessOpaqueReference) ?: invalidUrl())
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
    BusinessHttpResponse.SqlJson -> AgentSqlResultJson.encodeToString(responseSerializer, value)
    else -> BusinessJson.encode(responseSerializer, value)
}

public actual fun <P, B, R> BusinessHttpRoute<P, B, R>.decodeValue(bytes: ByteArray): R = when (response) {
    BusinessHttpResponse.NoContent -> error("No content for this route")
    BusinessHttpResponse.SqlJson -> {
        // Validate JSON/Unicode before the SQL-specific decoder; do not rewrite SQL cells or elapsed_ms.
        BusinessJson.decode(JsonObject.serializer(), bytes)
        AgentSqlResultJson.decodeFromString(responseSerializer, bytes.decodeToString(throwOnInvalidSequence = true))
    }
    else -> BusinessJson.decode(responseSerializer, bytes)
}
