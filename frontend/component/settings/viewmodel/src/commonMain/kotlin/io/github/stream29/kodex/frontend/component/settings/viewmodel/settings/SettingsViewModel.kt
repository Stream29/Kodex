package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.app.settings.contract.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createSettingsViewModel(
    initialPage: SettingsPage,
    global: GlobalSettingsViewModel,
    session: SessionSettingsViewModel,
    newSession: NewSessionSettingsViewModel,
    access: AccessSettingsViewModel?,
    ownerScope: CoroutineScope?,
): SettingsViewModel = SettingsViewModelImpl(initialPage, global, session, newSession, access, ownerScope)

private class SettingsViewModelImpl(
    initialPage: SettingsPage,
    override val global: GlobalSettingsViewModel,
    override val session: SessionSettingsViewModel,
    override val newSession: NewSessionSettingsViewModel,
    override val access: AccessSettingsViewModel?,
    ownerScope: CoroutineScope?,
) : SettingsViewModel {
    private val normalizedInitialPage: SettingsPage =
        if (initialPage == SettingsPage.CurrentSession && !session.state.value.showsCurrentSessionPage()) {
            SettingsPage.General
        } else {
            initialPage
        }
    private val page = MutableStateFlow(normalizedInitialPage)
    override val selectedPage = page.asStateFlow()
    private val observerJob: Job? = ownerScope?.let { SupervisorJob(it.coroutineContext[Job]) }
    private var closed = false

    init {
        if (normalizedInitialPage == SettingsPage.Providers) global.providersSettings.showPage()
        if (normalizedInitialPage == SettingsPage.Access) access?.showPage()
        if (ownerScope != null && observerJob != null) {
            CoroutineScope(ownerScope.coroutineContext + observerJob).launch(start = CoroutineStart.UNDISPATCHED) {
                session.state.collect { state ->
                    if (!closed && !state.showsCurrentSessionPage() && page.value == SettingsPage.CurrentSession) {
                        selectPage(SettingsPage.General)
                    }
                }
            }
        }
    }

    override fun selectPage(page: SettingsPage) {
        if (closed || this.page.value == page) return
        if (page == SettingsPage.CurrentSession && !session.state.value.showsCurrentSessionPage()) return
        if (this.page.value == SettingsPage.CurrentSession) session.hidePage()
        if (this.page.value == SettingsPage.Mcp) global.mcpSettings.hidePage()
        if (this.page.value == SettingsPage.Hooks) {
            global.hookSettings.hidePage()
            global.frontendErrorHooks.hidePage()
        }
        if (this.page.value == SettingsPage.ContextSources) global.contextSourceSettings.hidePage()
        if (this.page.value == SettingsPage.Providers) global.providersSettings.hidePage()
        if (this.page.value == SettingsPage.Access) access?.hidePage()
        if (this.page.value == SettingsPage.Environments) global.environmentSettings.hidePage()
        if (this.page.value == SettingsPage.NewSession) {
            newSession.hidePage()
            global.sessionTitleSettings.cancelPending()
        }
        global.dismissOperationFailure()
        this.page.value = page
        if (page == SettingsPage.Providers) global.providersSettings.showPage()
        if (page == SettingsPage.Access) access?.showPage()
    }

    override fun close() {
        if (closed) return
        closed = true
        observerJob?.cancel()
        global.dismissOperationFailure()
        try { access?.close() } finally {
            try { global.close() } finally {
                try { session.close() } finally { newSession.close() }
            }
        }
    }
}
