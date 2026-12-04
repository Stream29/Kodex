package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

public actual fun StableJsonTool.readSetCwdRecord(): SetCwdRecord? {
    if (!isBuiltinSetCwd(name, namespace)) return null
    val args = arguments as? JsonObject
    val fields = result as? JsonObject
    val code = fields.text("error_code")
    val failure = SetCwdFailure.entries.firstOrNull { it.name == code }
    val legacy = fields?.containsKey("workspace") != true && code == null
    return SetCwdRecord(
        target = if (legacy) readLegacySetCwdTarget(arguments) else args.reference("target"),
        previous = if (legacy) fields.referenceFrom("previous_environment_id", "previous_cwd")
            else fields.reference("previous_workspace"),
        updated = if (legacy) fields.referenceFrom("environment_id", "cwd") else fields.reference("workspace"),
        failure = failure,
        legacy = legacy,
    )
}

public actual fun readLegacySetCwdTarget(arguments: JsonElement): SetCwdWorkspace? =
    (arguments as? JsonObject).referenceFrom("environment_id", "path", trimId = true)

private fun JsonObject?.reference(key: String): SetCwdWorkspace? =
    (this?.get(key) as? JsonObject).referenceFrom("environment_id", "path")

private fun JsonObject?.referenceFrom(idKey: String, pathKey: String, trimId: Boolean = false): SetCwdWorkspace? {
    val id = text(idKey)?.let { if (trimId) it.trim() else it } ?: return null
    val path = text(pathKey) ?: return null
    return SetCwdWorkspace(id, path)
}

private fun JsonObject?.text(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
