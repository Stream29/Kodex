package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.identity.UserId

public enum class SettingsScope { User, Tenant }

public enum class SettingsSectionId { Profile, Notifications, Members, SharedSettings, Resources }

public enum class ResourcesTab { Providers, Environments, Acp, Mcp }

/** Ordered navigation shared by Web and TUI. The first entry is the scope's landing page. */
public object SettingsNavRegistry {
    public fun sections(scope: SettingsScope): List<SettingsSectionId> = when (scope) {
        SettingsScope.User -> listOf(
            SettingsSectionId.Profile, SettingsSectionId.Notifications,
            SettingsSectionId.SharedSettings, SettingsSectionId.Resources,
        )
        SettingsScope.Tenant -> listOf(
            SettingsSectionId.Members, SettingsSectionId.SharedSettings, SettingsSectionId.Resources,
        )
    }
}

/** [resourcesTab] remembers the last tab even while another section is selected. */
public data class SettingsNavState(
    public val scope: SettingsScope = SettingsScope.User,
    public val section: SettingsSectionId = SettingsNavRegistry.sections(scope).first(),
    public val resourcesTab: ResourcesTab = ResourcesTab.Providers,
)

/** Keep shared sections and the resource tab, otherwise open the target's landing page. */
public expect fun switchScope(state: SettingsNavState, target: SettingsScope): SettingsNavState

public expect fun normalizeNavState(state: SettingsNavState): SettingsNavState

public enum class SettingsWindowSizeClass { Expanded, Medium, Compact }

/** Width below 600 always selects Compact. Expanded requires at least 840 × 480 dp. */
public expect fun classifySettingsWindow(widthDp: Int, heightDp: Int): SettingsWindowSizeClass

/**
 * A bounded, path-safe namespace for the case-sensitive backend/user pair, not a credential.
 * @throws CharacterCodingException if an identifier contains malformed UTF-16.
 */
public expect fun opfsUserPartitionKey(backendInstanceId: String, userId: UserId): String
