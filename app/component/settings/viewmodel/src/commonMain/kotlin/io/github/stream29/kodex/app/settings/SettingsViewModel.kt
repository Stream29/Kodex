package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.app.acp.AcpConfigViewModel
import io.github.stream29.kodex.app.settings.contract.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

public actual fun createSettingsViewModel(
    initialPage: SettingsPage,
    global: GlobalSettingsViewModel,
    session: SessionSettingsViewModel,
    newSession: NewSessionSettingsViewModel,
    access: AccessSettingsViewModel?,
    acp: AcpConfigViewModel?,
): SettingsViewModel = SettingsViewModelImpl(initialPage, global, session, newSession, access, acp)

private class SettingsViewModelImpl(
    initialPage: SettingsPage,
    override val global: GlobalSettingsViewModel,
    override val session: SessionSettingsViewModel,
    override val newSession: NewSessionSettingsViewModel,
    override val access: AccessSettingsViewModel?,
    override val acp: AcpConfigViewModel?,
) : SettingsViewModel {
    private val page = MutableStateFlow(initialPage)
    override val selectedPage = page.asStateFlow()
    private var closed = false
    init {
        acp?.observeEnvironments(global.environmentSettings.environments)
        if (initialPage == SettingsPage.OpenAi) {
            global.accountUsage.refresh()
            global.modelCatalog.loadStatus()
        }
        if (initialPage == SettingsPage.Access) access?.showPage()
    }
    override fun selectPage(page: SettingsPage) {
        if (closed || this.page.value == page) return
        if (this.page.value == SettingsPage.CurrentSession) session.hidePage()
        if (this.page.value == SettingsPage.Mcp) global.mcpSettings.hidePage()
        if (this.page.value == SettingsPage.Hooks) {
            global.hookSettings.hidePage()
            global.frontendErrorHooks.hidePage()
        }
        if (this.page.value == SettingsPage.ContextSources) global.contextSourceSettings.hidePage()
        if (this.page.value == SettingsPage.OpenAi) global.authenticationSettings.hidePage()
        if (this.page.value == SettingsPage.Access) access?.hidePage()
        if (page != SettingsPage.OpenAi) global.usageReset.dismiss()
        this.page.value = page
        if (page == SettingsPage.OpenAi) {
            global.accountUsage.refresh()
            global.modelCatalog.loadStatus()
        }
        if (page == SettingsPage.Access) access?.showPage()
    }
    override fun close() {
        if (closed) return
        closed = true
        try { acp?.close() } finally {
            try { access?.close() } finally {
                try { global.close() } finally {
                    try { session.close() } finally { newSession.close() }
                }
            }
        }
    }
}
