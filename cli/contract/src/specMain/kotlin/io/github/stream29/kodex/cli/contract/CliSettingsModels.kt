@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.RecordedRunnerSetting
import io.github.stream29.kodex.rpc.models.RecordedTitleSetting
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

public class CliSettingsFormatException(message: String) : SerializationException(message)

public class CliSettingsEditRejected(
    public val code: String,
    override val message: String,
    public val statusCode: Int,
) : Exception(message)

@Serializable
public enum class CliSettingsDirectoryField(public val wireName: String) {
    @SerialName("defaultWorkspace")
    DefaultWorkspace("defaultWorkspace"),

    @SerialName("tenantContextDirs")
    TenantContextDirs("tenantContextDirs"),

    @SerialName("rejectedTenantContextDirs")
    RejectedTenantContextDirs("rejectedTenantContextDirs"),

    @SerialName("userCustomContextDirs")
    UserCustomContextDirs("userCustomContextDirs"),
    ;

    public companion object {
        public fun fromWireNameOrNull(raw: String): CliSettingsDirectoryField? =
            entries.firstOrNull { it.wireName == raw }
    }
}

@Serializable(with = CliSettingsRefSerializer::class)
public data class CliSettingsRef(
    public val revision: Long,
    public val field: CliSettingsDirectoryField,
    public val index: Int? = null,
) {
    init {
        require(revision >= 0L) { "ref.revision must be non-negative." }
        if (field == CliSettingsDirectoryField.DefaultWorkspace) {
            require(index == null) { "defaultWorkspace ref must not include index." }
        } else {
            require(index != null && index >= 0) { "${field.wireName} ref requires a non-negative index." }
        }
    }

    public fun describe(): String = buildString {
        append("revision=").append(revision)
        append(", field=").append(field.wireName)
        index?.let { append(", index=").append(it) }
    }
}

@Serializable(with = CliSettingsDirectoryEntrySerializer::class)
public sealed interface CliSettingsDirectoryEntry {
    /** Keeps the baseline entry verbatim without checking or rebinding display fields. */
    public data class RefOnly(public val ref: CliSettingsRef) : CliSettingsDirectoryEntry

    /** Keeps the baseline entry only when both display fields still match the current baseline projection. */
    public data class RefWithDisplay(
        public val ref: CliSettingsRef,
        public val envName: String?,
        public val path: String,
    ) : CliSettingsDirectoryEntry

    /** Adds or explicitly replaces an entry using a unique active environment name and validated path. */
    public data class Display(
        public val envName: String,
        public val path: String,
    ) : CliSettingsDirectoryEntry
}

@Serializable
public data class CliEffectiveSettingsDirectory(
    @SerialName("env_name") public val envName: String?,
    public val path: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("cwd_unusable_reason") public val cwdUnusableReason: String? = null,
)

@Serializable
public data class CliSettingsPatch(
    public val newLineKey: SettingChoice<NewLineKey> = SettingChoice.Default,
    @Serializable(with = CliSettingsDirectoryChoiceSerializer::class)
    public val defaultWorkspace: SettingChoice<CliSettingsDirectoryEntry> = SettingChoice.Default,
    @Serializable(with = CliRecordedRunnerChoiceSerializer::class)
    public val defaultRunner: SettingChoice<RecordedRunnerSetting> = SettingChoice.Default,
    @Serializable(with = CliRecordedTitleChoiceSerializer::class)
    public val sessionTitle: SettingChoice<RecordedTitleSetting> = SettingChoice.Default,
    public val webSearchProvider: SettingChoice<String> = SettingChoice.Default,
    public val imageProvider: SettingChoice<String> = SettingChoice.Default,
    public val environmentAgentsHome: SettingChoice<Boolean> = SettingChoice.Default,
    public val gitRoot: SettingChoice<Boolean> = SettingChoice.Default,
)

@Serializable
public data class CliEffectiveSettings(
    public val newLineKey: SettingChoice<NewLineKey>,
    public val defaultWorkspace: SettingChoice<CliEffectiveSettingsDirectory>,
    @Serializable(with = CliRecordedRunnerChoiceSerializer::class)
    public val defaultRunner: SettingChoice<RecordedRunnerSetting>,
    @Serializable(with = CliRecordedTitleChoiceSerializer::class)
    public val sessionTitle: SettingChoice<RecordedTitleSetting>,
    public val webSearchProvider: SettingChoice<String>,
    public val imageProvider: SettingChoice<String>,
    public val environmentAgentsHome: SettingChoice<Boolean>,
    public val gitRoot: SettingChoice<Boolean>,
)

@Serializable
public data class CliUserSettingsDocument(
    public val expectedRevision: Long,
    public val patch: CliSettingsPatch,
    public val rejectedTenantContextDirs: List<CliSettingsDirectoryEntry>,
    public val userCustomContextDirs: List<CliSettingsDirectoryEntry>,
)

@Serializable
public data class CliTenantSettingsDocument(
    public val expectedRevision: Long,
    public val patch: CliSettingsPatch,
    public val tenantContextDirs: List<CliSettingsDirectoryEntry>,
)

@Serializable
public data class CliEffectiveSettingsDocument(
    public val effective: CliEffectiveSettings,
    public val effectiveContextDirs: List<CliEffectiveSettingsDirectory>,
)

public expect object CliSettingsRefSerializer : KSerializer<CliSettingsRef> {
    public override val descriptor: SerialDescriptor
    public override fun serialize(encoder: Encoder, value: CliSettingsRef)
    public override fun deserialize(decoder: Decoder): CliSettingsRef
}

public expect object CliSettingsDirectoryEntrySerializer : KSerializer<CliSettingsDirectoryEntry> {
    public override val descriptor: SerialDescriptor
    public override fun serialize(encoder: Encoder, value: CliSettingsDirectoryEntry)
    public override fun deserialize(decoder: Decoder): CliSettingsDirectoryEntry
}

internal expect object CliSettingsDirectoryChoiceSerializer : KSerializer<SettingChoice<CliSettingsDirectoryEntry>> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: SettingChoice<CliSettingsDirectoryEntry>)
    override fun deserialize(decoder: Decoder): SettingChoice<CliSettingsDirectoryEntry>
}

internal expect object CliRecordedRunnerChoiceSerializer : KSerializer<SettingChoice<RecordedRunnerSetting>> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: SettingChoice<RecordedRunnerSetting>)
    override fun deserialize(decoder: Decoder): SettingChoice<RecordedRunnerSetting>
}

internal expect object CliRecordedTitleChoiceSerializer : KSerializer<SettingChoice<RecordedTitleSetting>> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: SettingChoice<RecordedTitleSetting>)
    override fun deserialize(decoder: Decoder): SettingChoice<RecordedTitleSetting>
}

public expect fun projectUserSettings(
    snapshot: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CliUserSettingsDocument

public expect fun projectTenantSettings(
    snapshot: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CliTenantSettingsDocument

public expect fun projectEffectiveSettings(
    snapshot: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CliEffectiveSettingsDocument

public expect fun resolveUserSettingsUpdate(
    request: CliUserSettingsDocument,
    current: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CompareAndSetUserSettingsRequest?

public expect fun resolveTenantSettingsUpdate(
    request: CliTenantSettingsDocument,
    current: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CompareAndSetTenantSettingsRequest?

/**
 * Decodes strict CLI settings/override JSON after rejecting duplicate object member names and
 * excessive nesting depth. Throws [CliSettingsFormatException] on syntax or schema violations.
 */
public expect fun <T> decodeCliSettingsDocument(
    serializer: DeserializationStrategy<T>,
    raw: String,
    fallbackMessage: String,
): T
