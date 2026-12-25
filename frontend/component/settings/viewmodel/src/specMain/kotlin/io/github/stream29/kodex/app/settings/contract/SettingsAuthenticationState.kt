package io.github.stream29.kodex.app.settings.contract

/** One account-management command owned by Settings > OpenAI. */
public enum class SettingsAuthenticationOperation {
    /** Delete the selected credential from cloud storage; no remote revoke. */
    Logout,

    /** Rename a cloud OpenAI credential label. */
    Rename,
}

/** Frontend-safe lifecycle, independent of the shared authentication projection. */
public sealed interface SettingsAuthenticationOperationState {
    /** Render normal credential list, add/switch/rename/relogin/delete actions. */
    public data object Idle : SettingsAuthenticationOperationState
    /** Disable mutating actions and show progress during credential deletion. */
    public data object SigningOut : SettingsAuthenticationOperationState
    /** Disable mutating actions and show progress during credential rename. */
    public data object Renaming : SettingsAuthenticationOperationState

    /**
     * Render the operation-specific diagnostic and an acknowledgement. An unknown failure does not
     * prove credentials were kept or removed. The host remains the shared failure authority.
     */
    public data class Failed(
        public val operation: SettingsAuthenticationOperation,
        public val diagnostic: String? = null,
    ) : SettingsAuthenticationOperationState
}
