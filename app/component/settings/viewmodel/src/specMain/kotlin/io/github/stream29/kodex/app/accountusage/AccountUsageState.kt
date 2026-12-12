package io.github.stream29.kodex.app.accountusage

import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.snapshotOrNull

public data class AccountUsageState(public val usage: SettingsAccountUsageState) {
    public val actionsVisible: Boolean get() = usage != SettingsAccountUsageState.Unavailable
    public val refreshEnabled: Boolean get() = actionsVisible &&
        usage !is SettingsAccountUsageState.Loading && usage !is SettingsAccountUsageState.Redeeming
    public val resetEnabled: Boolean get() {
        if (usage !is SettingsAccountUsageState.Available) return false
        val credits = usage.snapshotOrNull()?.resetCredits ?: return false
        return (credits.availableCount ?: 0L) > 0L || !credits.credits.isNullOrEmpty()
    }
}
