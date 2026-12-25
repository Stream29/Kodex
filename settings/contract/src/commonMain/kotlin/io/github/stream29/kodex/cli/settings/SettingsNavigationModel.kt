package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.identity.UserId
import org.kotlincrypto.hash.sha2.SHA256

public actual fun switchScope(state: SettingsNavState, target: SettingsScope): SettingsNavState =
    normalizeNavState(state.copy(scope = target))

public actual fun normalizeNavState(state: SettingsNavState): SettingsNavState {
    val sections = SettingsNavRegistry.sections(state.scope)
    return if (state.section in sections) state else state.copy(section = sections.first())
}

public actual fun classifySettingsWindow(widthDp: Int, heightDp: Int): SettingsWindowSizeClass = when {
    widthDp < 600 -> SettingsWindowSizeClass.Compact
    widthDp < 840 || heightDp < 480 -> SettingsWindowSizeClass.Medium
    else -> SettingsWindowSizeClass.Expanded
}

public actual fun opfsUserPartitionKey(backendInstanceId: String, userId: UserId): String {
    val pair = "${backendInstanceId.length}:$backendInstanceId${userId.value}"
    return "user-" + SHA256().digest(pair.encodeToByteArray(throwOnInvalidSequence = true)).toHexString()
}
