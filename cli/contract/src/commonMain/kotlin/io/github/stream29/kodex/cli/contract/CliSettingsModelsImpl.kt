@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.isCwdEnvironmentName
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.RecordedRunnerSetting
import io.github.stream29.kodex.rpc.models.RecordedRunnerSettingSerializer
import io.github.stream29.kodex.rpc.models.RecordedTitleSetting
import io.github.stream29.kodex.rpc.models.RecordedTitleSettingSerializer
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.effective
import io.github.stream29.kodex.rpc.models.effectiveContextDirs
import io.github.stream29.kodex.rpc.models.requireSettingsDirectory
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MaxSettingsJsonDepth: Int = 64
private const val HttpBadRequestStatus: Int = 400
private const val HttpConflictStatus: Int = 409

private val AllowedRefKeys: Set<String> = setOf("revision", "field", "index")
private val AllowedDirectoryEntryKeys: Set<String> = setOf("ref", "env_name", "path")

public actual object CliSettingsRefSerializer : KSerializer<CliSettingsRef> {
    public actual override val descriptor: SerialDescriptor = buildClassSerialDescriptor("CliSettingsRef")

    public actual override fun serialize(encoder: Encoder, value: CliSettingsRef) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("CliSettingsRef requires JSON serialization.")
        jsonEncoder.encodeJsonElement(encodeSettingsRef(value))
    }

    public actual override fun deserialize(decoder: Decoder): CliSettingsRef {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("CliSettingsRef requires JSON deserialization.")
        return decodeSettingsRef(jsonDecoder.decodeJsonElement())
    }
}

public actual object CliSettingsDirectoryEntrySerializer : KSerializer<CliSettingsDirectoryEntry> {
    public actual override val descriptor: SerialDescriptor = buildClassSerialDescriptor("CliSettingsDirectoryEntry")

    public actual override fun serialize(encoder: Encoder, value: CliSettingsDirectoryEntry) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("CliSettingsDirectoryEntry requires JSON serialization.")
        val element = when (value) {
            is CliSettingsDirectoryEntry.RefOnly -> buildJsonObject {
                put("ref", encodeSettingsRef(value.ref))
            }
            is CliSettingsDirectoryEntry.RefWithDisplay -> buildJsonObject {
                put("ref", encodeSettingsRef(value.ref))
                put("env_name", value.envName?.let(::JsonPrimitive) ?: JsonNull)
                put("path", value.path)
            }
            is CliSettingsDirectoryEntry.Display -> buildJsonObject {
                put("env_name", value.envName)
                put("path", value.path)
            }
        }
        jsonEncoder.encodeJsonElement(element)
    }

    public actual override fun deserialize(decoder: Decoder): CliSettingsDirectoryEntry {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("CliSettingsDirectoryEntry requires JSON deserialization.")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw CliSettingsFormatException("Settings directory entry must be a JSON object.")
        if (obj.keys.any { it !in AllowedDirectoryEntryKeys }) {
            throw CliSettingsFormatException(
                "Unexpected field in settings directory entry; allowed fields are ref, env_name, and path.",
            )
        }
        val hasRef = "ref" in obj
        val hasEnvName = "env_name" in obj
        val hasPath = "path" in obj
        if (hasRef) {
            val ref = decodeSettingsRef(obj.getValue("ref"))
            if (!hasEnvName && !hasPath) return CliSettingsDirectoryEntry.RefOnly(ref)
            if (hasEnvName != hasPath) {
                throw CliSettingsFormatException(
                    "Directory entry with 'ref' must supply both 'env_name' and 'path', or omit both to keep the baseline entry unchanged.",
                )
            }
            val envName = obj.getValue("env_name").requireNullableString("env_name")
            val path = obj.getValue("path").requireString("path")
            return CliSettingsDirectoryEntry.RefWithDisplay(ref = ref, envName = envName, path = path)
        }
        if (!hasEnvName || !hasPath) {
            throw CliSettingsFormatException("Directory entry without 'ref' must supply both 'env_name' and 'path'.")
        }
        val envName = obj.getValue("env_name").requireString("env_name")
        if (envName.isBlank()) throw CliSettingsFormatException("env_name must not be blank.")
        val path = obj.getValue("path").requireString("path")
        return CliSettingsDirectoryEntry.Display(envName = envName, path = path)
    }
}

internal actual object CliSettingsDirectoryChoiceSerializer : KSerializer<SettingChoice<CliSettingsDirectoryEntry>> {
    private val delegate by lazy { SettingChoice.serializer(CliSettingsDirectoryEntrySerializer) }
    actual override val descriptor: SerialDescriptor get() = delegate.descriptor

    actual override fun serialize(encoder: Encoder, value: SettingChoice<CliSettingsDirectoryEntry>) {
        encoder.encodeSerializableValue(delegate, value)
    }

    actual override fun deserialize(decoder: Decoder): SettingChoice<CliSettingsDirectoryEntry> =
        decoder.decodeSerializableValue(delegate)
}

internal actual object CliRecordedRunnerChoiceSerializer : KSerializer<SettingChoice<RecordedRunnerSetting>> {
    private val delegate by lazy { SettingChoice.serializer(RecordedRunnerSettingSerializer) }
    actual override val descriptor: SerialDescriptor get() = delegate.descriptor

    actual override fun serialize(encoder: Encoder, value: SettingChoice<RecordedRunnerSetting>) {
        encoder.encodeSerializableValue(delegate, value)
    }

    actual override fun deserialize(decoder: Decoder): SettingChoice<RecordedRunnerSetting> =
        decoder.decodeSerializableValue(delegate)
}

internal actual object CliRecordedTitleChoiceSerializer : KSerializer<SettingChoice<RecordedTitleSetting>> {
    private val delegate by lazy { SettingChoice.serializer(RecordedTitleSettingSerializer) }
    actual override val descriptor: SerialDescriptor get() = delegate.descriptor

    actual override fun serialize(encoder: Encoder, value: SettingChoice<RecordedTitleSetting>) {
        encoder.encodeSerializableValue(delegate, value)
    }

    actual override fun deserialize(decoder: Decoder): SettingChoice<RecordedTitleSetting> =
        decoder.decodeSerializableValue(delegate)
}

public actual fun projectUserSettings(
    snapshot: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CliUserSettingsDocument = CliUserSettingsDocument(
    expectedRevision = snapshot.userRevision,
    patch = snapshot.userPatch.projectForLayer(snapshot.userRevision, environments),
    rejectedTenantContextDirs = snapshot.rejectedTenantContextDirs.mapIndexed { index, cwd ->
        cwd.projectWithRef(
            CliSettingsRef(snapshot.userRevision, CliSettingsDirectoryField.RejectedTenantContextDirs, index),
            environments,
        )
    },
    userCustomContextDirs = snapshot.userCustomContextDirs.mapIndexed { index, cwd ->
        cwd.projectWithRef(
            CliSettingsRef(snapshot.userRevision, CliSettingsDirectoryField.UserCustomContextDirs, index),
            environments,
        )
    },
)

public actual fun projectTenantSettings(
    snapshot: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CliTenantSettingsDocument = CliTenantSettingsDocument(
    expectedRevision = snapshot.tenantRevision,
    patch = snapshot.tenantPatch.projectForLayer(snapshot.tenantRevision, environments),
    tenantContextDirs = snapshot.tenantContextDirs.mapIndexed { index, cwd ->
        cwd.projectWithRef(
            CliSettingsRef(snapshot.tenantRevision, CliSettingsDirectoryField.TenantContextDirs, index),
            environments,
        )
    },
)

public actual fun projectEffectiveSettings(
    snapshot: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CliEffectiveSettingsDocument {
    val activeNameCounts = countActiveEnvironmentNames(environments)
    val effective: EffectiveSharedSettings = snapshot.effective
    return CliEffectiveSettingsDocument(
        effective = CliEffectiveSettings(
            newLineKey = effective.newLineKey,
            defaultWorkspace = when (val choice = effective.defaultWorkspace) {
                SettingChoice.Default -> SettingChoice.Default
                SettingChoice.Unset -> SettingChoice.Unset
                is SettingChoice.Set -> SettingChoice.Set(
                    projectEffectiveDirectory(environments, activeNameCounts, choice.value),
                )
            },
            defaultRunner = effective.defaultRunner,
            sessionTitle = effective.sessionTitle,
            webSearchProvider = effective.webSearchProvider,
            imageProvider = effective.imageProvider,
            environmentAgentsHome = effective.environmentAgentsHome,
            gitRoot = effective.gitRoot,
        ),
        effectiveContextDirs = snapshot.effectiveContextDirs.map { cwd ->
            projectEffectiveDirectory(environments, activeNameCounts, cwd)
        },
    )
}

public actual fun resolveUserSettingsUpdate(
    request: CliUserSettingsDocument,
    current: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CompareAndSetUserSettingsRequest? {
    if (request.expectedRevision != current.userRevision) return null
    val patch = resolvePatch(
        scope = ResourceScope.User,
        expectedRevision = request.expectedRevision,
        patch = request.patch,
        baselinePatch = current.userPatch,
        environments = environments,
    )
    val rejected = request.rejectedTenantContextDirs.map { entry ->
        resolveDirectoryEntry(
            scope = ResourceScope.User,
            expectedRevision = request.expectedRevision,
            targetField = CliSettingsDirectoryField.RejectedTenantContextDirs,
            entry = entry,
            environments = environments,
            baselineForRef = { ref ->
                current.rejectedTenantContextDirs.getOrNull(checkNotNull(ref.index))
                    ?: throw refNotFound(ref, request.expectedRevision)
            },
        )
    }
    val custom = request.userCustomContextDirs.map { entry ->
        resolveDirectoryEntry(
            scope = ResourceScope.User,
            expectedRevision = request.expectedRevision,
            targetField = CliSettingsDirectoryField.UserCustomContextDirs,
            entry = entry,
            environments = environments,
            baselineForRef = { ref ->
                current.userCustomContextDirs.getOrNull(checkNotNull(ref.index))
                    ?: throw refNotFound(ref, request.expectedRevision)
            },
        )
    }
    return CompareAndSetUserSettingsRequest(
        expectedRevision = request.expectedRevision,
        patch = patch,
        rejectedTenantContextDirs = rejected,
        userCustomContextDirs = custom,
    )
}

public actual fun resolveTenantSettingsUpdate(
    request: CliTenantSettingsDocument,
    current: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CompareAndSetTenantSettingsRequest? {
    if (request.expectedRevision != current.tenantRevision) return null
    val patch = resolvePatch(
        scope = ResourceScope.Tenant,
        expectedRevision = request.expectedRevision,
        patch = request.patch,
        baselinePatch = current.tenantPatch,
        environments = environments,
    )
    val dirs = request.tenantContextDirs.map { entry ->
        resolveDirectoryEntry(
            scope = ResourceScope.Tenant,
            expectedRevision = request.expectedRevision,
            targetField = CliSettingsDirectoryField.TenantContextDirs,
            entry = entry,
            environments = environments,
            baselineForRef = { ref ->
                current.tenantContextDirs.getOrNull(checkNotNull(ref.index))
                    ?: throw refNotFound(ref, request.expectedRevision)
            },
        )
    }
    return CompareAndSetTenantSettingsRequest(
        expectedRevision = request.expectedRevision,
        patch = patch,
        tenantContextDirs = dirs,
    )
}

public actual fun <T> decodeCliSettingsDocument(
    serializer: DeserializationStrategy<T>,
    raw: String,
    fallbackMessage: String,
): T = try {
    rejectDuplicateJsonKeys(raw)
    CliJson.decodeFromString(serializer, raw)
} catch (invalid: CliSettingsFormatException) {
    throw CliSettingsFormatException(invalid.message ?: fallbackMessage)
} catch (_: IllegalArgumentException) {
    throw CliSettingsFormatException(fallbackMessage)
}

private fun encodeSettingsRef(ref: CliSettingsRef): JsonObject = buildJsonObject {
    put("revision", ref.revision)
    put("field", ref.field.wireName)
    ref.index?.let { put("index", it) }
}

private fun decodeSettingsRef(element: JsonElement): CliSettingsRef {
    val obj = element as? JsonObject
        ?: throw CliSettingsFormatException("ref must be a JSON object.")
    if (obj.keys.any { it !in AllowedRefKeys }) {
        throw CliSettingsFormatException("Unexpected field in ref; allowed fields are revision, field, and index.")
    }
    val revision = obj["revision"]?.requireCanonicalNonNegativeLong("ref.revision")
        ?: throw CliSettingsFormatException("ref.revision is required.")
    val fieldRaw = obj["field"]?.requireString("ref.field")
        ?: throw CliSettingsFormatException("ref.field is required.")
    val field = CliSettingsDirectoryField.fromWireNameOrNull(fieldRaw)
        ?: throw CliSettingsFormatException(
            "Unknown ref.field; expected defaultWorkspace, tenantContextDirs, rejectedTenantContextDirs, or userCustomContextDirs.",
        )
    val index = if (field == CliSettingsDirectoryField.DefaultWorkspace) {
        if ("index" in obj) {
            throw CliSettingsFormatException("defaultWorkspace ref must not include index.")
        }
        null
    } else {
        val rawIndex = obj["index"]?.requireCanonicalNonNegativeLong("ref.index")
            ?: throw CliSettingsFormatException("${field.wireName} ref requires a non-negative index.")
        if (rawIndex > Int.MAX_VALUE) {
            throw CliSettingsFormatException("ref.index overflows Int.")
        }
        rawIndex.toInt()
    }
    return CliSettingsRef(revision = revision, field = field, index = index)
}

private fun JsonElement.requireString(label: String): String {
    val primitive = this as? JsonPrimitive
        ?: throw CliSettingsFormatException("$label must be a JSON string.")
    if (!primitive.isString) {
        throw CliSettingsFormatException("$label must be a JSON string.")
    }
    return primitive.content
}

private fun JsonElement.requireNullableString(label: String): String? =
    if (this is JsonNull) null else requireString(label)

private fun JsonElement.requireCanonicalNonNegativeLong(label: String): Long {
    val primitive = this as? JsonPrimitive
        ?: throw CliSettingsFormatException("$label must be a non-negative integer.")
    if (primitive.isString) {
        throw CliSettingsFormatException("$label must be a non-negative integer.")
    }
    val raw = primitive.content
    val canonical = raw == "0" || (raw.isNotEmpty() && raw[0] in '1'..'9' && raw.all { it in '0'..'9' })
    if (!canonical) {
        throw CliSettingsFormatException("$label must be a non-negative integer.")
    }
    return raw.toLongOrNull() ?: throw CliSettingsFormatException("$label overflows Long.")
}

private fun resolvePatch(
    scope: ResourceScope,
    expectedRevision: Long,
    patch: CliSettingsPatch,
    baselinePatch: SharedSettingsPatch,
    environments: List<EnvironmentDescriptor>,
): SharedSettingsPatch {
    val defaultWorkspace = when (val choice = patch.defaultWorkspace) {
        SettingChoice.Default -> SettingChoice.Default
        SettingChoice.Unset -> SettingChoice.Unset
        is SettingChoice.Set -> SettingChoice.Set(
            resolveDirectoryEntry(
                scope = scope,
                expectedRevision = expectedRevision,
                targetField = CliSettingsDirectoryField.DefaultWorkspace,
                entry = choice.value,
                environments = environments,
                baselineForRef = { ref ->
                    (baselinePatch.defaultWorkspace as? SettingChoice.Set)?.value
                        ?: throw CliSettingsEditRejected(
                            code = "settings_ref_not_found",
                            message = "Referenced defaultWorkspace at revision $expectedRevision is not set in the current baseline (${ref.describe()}).",
                            statusCode = HttpConflictStatus,
                        )
                },
            ),
        )
    }
    return SharedSettingsPatch(
        newLineKey = patch.newLineKey,
        defaultWorkspace = defaultWorkspace,
        defaultRunner = patch.defaultRunner,
        sessionTitle = patch.sessionTitle,
        webSearchProvider = patch.webSearchProvider,
        imageProvider = patch.imageProvider,
        environmentAgentsHome = patch.environmentAgentsHome,
        gitRoot = patch.gitRoot,
    )
}

private fun resolveDirectoryEntry(
    scope: ResourceScope,
    expectedRevision: Long,
    targetField: CliSettingsDirectoryField,
    entry: CliSettingsDirectoryEntry,
    environments: List<EnvironmentDescriptor>,
    baselineForRef: (CliSettingsRef) -> AgentCwd,
): AgentCwd = when (entry) {
    is CliSettingsDirectoryEntry.RefOnly -> resolveRefFromBaseline(
        scope = scope,
        expectedRevision = expectedRevision,
        targetField = targetField,
        ref = entry.ref,
        baselineForRef = baselineForRef,
    )
    is CliSettingsDirectoryEntry.RefWithDisplay -> {
        val baseline = resolveRefFromBaseline(
            scope = scope,
            expectedRevision = expectedRevision,
            targetField = targetField,
            ref = entry.ref,
            baselineForRef = baselineForRef,
        )
        val projectedEnvName = projectSettingsEnvName(environments, baseline.environmentId)
        if (entry.envName != projectedEnvName || entry.path != baseline.path) {
            throw CliSettingsEditRejected(
                code = "settings_ref_mismatch",
                message = "Entry for ${targetField.wireName} (${entry.ref.describe()}) does not match the current baseline projection. " +
                    "Run 'kodex settings get --scope ${scope.wireName()}' to refresh, " +
                    "omit 'env_name' and 'path' to keep the referenced entry unchanged, " +
                    "or remove 'ref' to explicitly replace it.",
                statusCode = HttpConflictStatus,
            )
        }
        baseline
    }
    is CliSettingsDirectoryEntry.Display -> {
        val env = try {
            resolveCliEnvironmentByName(environments, entry.envName)
        } catch (rejected: CliOperationRejected) {
            throw CliSettingsEditRejected(
                code = rejected.code,
                message = rejected.diagnostic,
                statusCode = HttpBadRequestStatus,
            )
        }
        try {
            requireSettingsDirectory(AgentCwd(env.environmentId.value, entry.path))
        } catch (invalid: IllegalArgumentException) {
            val rawMessage = invalid.message?.takeIf(String::isNotBlank)
            val safeMessage = if (rawMessage != null && env.environmentId.value !in rawMessage) {
                rawMessage
            } else {
                "Invalid settings directory path for '${entry.envName}'."
            }
            throw CliSettingsEditRejected(
                code = "invalid_directory",
                message = safeMessage,
                statusCode = HttpBadRequestStatus,
            )
        }
    }
}

private fun resolveRefFromBaseline(
    scope: ResourceScope,
    expectedRevision: Long,
    targetField: CliSettingsDirectoryField,
    ref: CliSettingsRef,
    baselineForRef: (CliSettingsRef) -> AgentCwd,
): AgentCwd {
    if (ref.revision != expectedRevision) {
        throw CliSettingsEditRejected(
            code = "stale_settings_ref",
            message = "Reference revision ${ref.revision} does not match expectedRevision $expectedRevision for ${targetField.wireName}. " +
                "Run 'kodex settings get --scope ${scope.wireName()}' again, or remove 'ref' to replace the entry explicitly.",
            statusCode = HttpConflictStatus,
        )
    }
    if (ref.field != targetField) {
        throw CliSettingsEditRejected(
            code = "invalid_settings_ref",
            message = "Reference field '${ref.field.wireName}' cannot be used for '${targetField.wireName}' in ${scope.wireName()} settings. " +
                "Cross-layer and cross-field references are not allowed.",
            statusCode = HttpBadRequestStatus,
        )
    }
    return baselineForRef(ref)
}

private fun refNotFound(ref: CliSettingsRef, expectedRevision: Long): CliSettingsEditRejected =
    CliSettingsEditRejected(
        code = "settings_ref_not_found",
        message = "Reference index ${ref.index} is out of bounds for ${ref.field.wireName} at revision $expectedRevision.",
        statusCode = HttpConflictStatus,
    )

private fun SharedSettingsPatch.projectForLayer(
    revision: Long,
    environments: List<EnvironmentDescriptor>,
): CliSettingsPatch = CliSettingsPatch(
    newLineKey = newLineKey,
    defaultWorkspace = when (val choice = defaultWorkspace) {
        SettingChoice.Default -> SettingChoice.Default
        SettingChoice.Unset -> SettingChoice.Unset
        is SettingChoice.Set -> SettingChoice.Set(
            choice.value.projectWithRef(
                CliSettingsRef(revision, CliSettingsDirectoryField.DefaultWorkspace),
                environments,
            ),
        )
    },
    defaultRunner = defaultRunner,
    sessionTitle = sessionTitle,
    webSearchProvider = webSearchProvider,
    imageProvider = imageProvider,
    environmentAgentsHome = environmentAgentsHome,
    gitRoot = gitRoot,
)

private fun AgentCwd.projectWithRef(
    ref: CliSettingsRef,
    environments: List<EnvironmentDescriptor>,
): CliSettingsDirectoryEntry.RefWithDisplay = CliSettingsDirectoryEntry.RefWithDisplay(
    ref = ref,
    envName = projectSettingsEnvName(environments, environmentId),
    path = path,
)

private fun projectSettingsEnvName(
    environments: List<EnvironmentDescriptor>,
    environmentId: String,
): String? = environments
    .singleOrNull { it.environmentId.value == environmentId }
    ?.takeUnless(::isTombstoneEnvironment)
    ?.displayName
    ?.takeIf(String::isNotBlank)

private fun countActiveEnvironmentNames(environments: List<EnvironmentDescriptor>): Map<String, Int> =
    environments
        .filter { it.status != EnvironmentStatus.Revoked && !isTombstoneEnvironment(it) && it.displayName.isNotBlank() }
        .groupingBy { it.displayName }
        .eachCount()

private fun projectEffectiveDirectory(
    environments: List<EnvironmentDescriptor>,
    activeNameCounts: Map<String, Int>,
    cwd: AgentCwd,
): CliEffectiveSettingsDirectory {
    val descriptor = environments.singleOrNull { it.environmentId.value == cwd.environmentId }
    val publicName = descriptor?.takeUnless(::isTombstoneEnvironment)?.displayName?.takeIf(String::isNotBlank)
    val reason = when {
        descriptor == null -> "unavailable"
        publicName == null -> "name_unavailable"
        descriptor.status == EnvironmentStatus.Revoked -> "revoked"
        !isCwdEnvironmentName(publicName) -> "name_contains_colon"
        (activeNameCounts[publicName] ?: 0) > 1 -> "ambiguous_name"
        else -> null
    }
    return CliEffectiveSettingsDirectory(
        envName = publicName,
        path = cwd.path,
        cwdUnusableReason = reason,
    )
}

private fun ResourceScope.wireName(): String = when (this) {
    ResourceScope.User -> "user"
    ResourceScope.Tenant -> "tenant"
}

private enum class JsonScanState {
    RootValue,
    Done,
    ObjectKeyOrEnd,
    ObjectKey,
    ObjectColon,
    ObjectValue,
    ObjectCommaOrEnd,
    ArrayValueOrEnd,
    ArrayValue,
    ArrayCommaOrEnd,
}

private class JsonScanFrame(
    var state: JsonScanState,
    val keys: MutableSet<String>?,
)

private fun rejectDuplicateJsonKeys(text: String) {
    val stack = ArrayDeque<JsonScanFrame>()
    var state = JsonScanState.RootValue
    var index = skipScanWhitespace(text, 0)

    fun finishValue() {
        state = if (stack.isEmpty()) {
            JsonScanState.Done
        } else {
            val top = stack.last()
            if (top.keys != null) JsonScanState.ObjectCommaOrEnd else JsonScanState.ArrayCommaOrEnd
        }
    }

    fun consumeValue() {
        if (index >= text.length) throw CliSettingsFormatException("Invalid settings JSON.")
        when (text[index]) {
            '{' -> {
                if (stack.size >= MaxSettingsJsonDepth) {
                    throw CliSettingsFormatException("Settings JSON nesting exceeds limit.")
                }
                if (stack.isNotEmpty()) {
                    val parent = stack.last()
                    parent.state = if (parent.keys != null) JsonScanState.ObjectCommaOrEnd else JsonScanState.ArrayCommaOrEnd
                }
                stack.addLast(JsonScanFrame(JsonScanState.ObjectKeyOrEnd, linkedSetOf()))
                state = JsonScanState.ObjectKeyOrEnd
                index++
            }
            '[' -> {
                if (stack.size >= MaxSettingsJsonDepth) {
                    throw CliSettingsFormatException("Settings JSON nesting exceeds limit.")
                }
                if (stack.isNotEmpty()) {
                    val parent = stack.last()
                    parent.state = if (parent.keys != null) JsonScanState.ObjectCommaOrEnd else JsonScanState.ArrayCommaOrEnd
                }
                stack.addLast(JsonScanFrame(JsonScanState.ArrayValueOrEnd, null))
                state = JsonScanState.ArrayValueOrEnd
                index++
            }
            '"' -> {
                index = skipScanStringEnd(text, index)
                finishValue()
            }
            ',', ']', '}', ':' -> throw CliSettingsFormatException("Invalid settings JSON.")
            else -> {
                val start = index
                while (index < text.length && text[index] !in " \t\n\r,}]") {
                    index++
                }
                if (index == start) throw CliSettingsFormatException("Invalid settings JSON.")
                finishValue()
            }
        }
    }

    while (state != JsonScanState.Done) {
        index = skipScanWhitespace(text, index)
        if (index >= text.length) throw CliSettingsFormatException("Invalid settings JSON.")
        when (state) {
            JsonScanState.RootValue,
            JsonScanState.ObjectValue,
            JsonScanState.ArrayValue,
            -> consumeValue()

            JsonScanState.ObjectKeyOrEnd -> if (text[index] == '}') {
                stack.removeLast()
                index++
                state = if (stack.isEmpty()) JsonScanState.Done else stack.last().state
            } else {
                state = JsonScanState.ObjectKey
            }

            JsonScanState.ObjectKey -> {
                if (text[index] != '"') throw CliSettingsFormatException("Invalid settings JSON.")
                val keyEnd = skipScanStringEnd(text, index)
                val key = try {
                    CliJson.decodeFromString(String.serializer(), text.substring(index, keyEnd))
                } catch (_: IllegalArgumentException) {
                    throw CliSettingsFormatException("Invalid settings JSON.")
                }
                if (!checkNotNull(stack.last().keys).add(key)) {
                    throw CliSettingsFormatException("Duplicate JSON member name.")
                }
                index = keyEnd
                state = JsonScanState.ObjectColon
            }

            JsonScanState.ObjectColon -> {
                if (text[index] != ':') throw CliSettingsFormatException("Invalid settings JSON.")
                index++
                state = JsonScanState.ObjectValue
            }

            JsonScanState.ObjectCommaOrEnd -> when (text[index]) {
                ',' -> {
                    index++
                    state = JsonScanState.ObjectKey
                }
                '}' -> {
                    stack.removeLast()
                    index++
                    state = if (stack.isEmpty()) JsonScanState.Done else stack.last().state
                }
                else -> throw CliSettingsFormatException("Invalid settings JSON.")
            }

            JsonScanState.ArrayValueOrEnd -> if (text[index] == ']') {
                stack.removeLast()
                index++
                state = if (stack.isEmpty()) JsonScanState.Done else stack.last().state
            } else {
                state = JsonScanState.ArrayValue
            }

            JsonScanState.ArrayCommaOrEnd -> when (text[index]) {
                ',' -> {
                    index++
                    state = JsonScanState.ArrayValue
                }
                ']' -> {
                    stack.removeLast()
                    index++
                    state = if (stack.isEmpty()) JsonScanState.Done else stack.last().state
                }
                else -> throw CliSettingsFormatException("Invalid settings JSON.")
            }

            JsonScanState.Done -> break
        }
    }
    if (skipScanWhitespace(text, index) != text.length) {
        throw CliSettingsFormatException("Invalid settings JSON.")
    }
}

private fun skipScanWhitespace(text: String, start: Int): Int {
    var index = start
    while (index < text.length) {
        when (text[index]) {
            ' ', '\t', '\n', '\r' -> index++
            else -> return index
        }
    }
    return index
}

private fun skipScanStringEnd(text: String, start: Int): Int {
    var index = start + 1
    while (index < text.length) {
        val ch = text[index]
        when {
            ch == '\\' -> {
                if (index + 1 >= text.length) throw CliSettingsFormatException("Invalid settings JSON.")
                index += 2
            }
            ch == '"' -> return index + 1
            ch < ' ' -> throw CliSettingsFormatException("Invalid settings JSON.")
            else -> index++
        }
    }
    throw CliSettingsFormatException("Invalid settings JSON.")
}
