package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.settings.MinimumSidebarWidthColumns
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import io.github.stream29.kodex.rpc.models.CliSidebarSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

internal fun createSidebarSettingsViewModel(
    global: RpcGlobalSettings,
    scope: CoroutineScope,
    initialized: Boolean,
): SidebarSettingsViewModel = SidebarSettingsViewModelImpl(global, scope, initialized)

/** The saved preferences seed this invocation; opening a panel is local UI state. */
internal class SidebarSettingsViewModelImpl(
    private val global: RpcGlobalSettings,
    scope: CoroutineScope,
    private var initialized: Boolean,
) : SidebarSettingsViewModel {
    private val selections = MutableStateFlow(global.frontend.settings.value.sidebars)

    private fun project(values: CliSidebarSettings, widths: Pair<Int, Int>): SidebarSettings {
        return SidebarSettings(values.activeLeft, values.activeRight,
            widths.first.coerceAtLeast(MinimumSidebarWidthColumns),
            widths.second.coerceAtLeast(MinimumSidebarWidthColumns))
    }
    override val state = combine(selections, global.sidebarWidths, ::project)
        .stateIn(scope, SharingStarted.Eagerly, project(selections.value, global.sidebarWidths.value))
    override val requestedWidths = global.requestedSidebarWidths
    override fun resizeRequestedWidth(side: ToolWindowSide, columns: Double) {
        global.resizeSidebar(side, columns.coerceAtLeast(MinimumSidebarWidthColumns.toDouble()))
    }
    override fun initializeViewport(columns: Int) {
        if (initialized) return
        require(columns >= 0)
        initialized = true
        global.resizeSidebars(columns / 4, columns / 4)
    }
    override suspend fun toggle(id: ToolWindowId) {
        selections.update { sidebars ->
            when (id.side) {
                ToolWindowSide.Left -> sidebars.copy(activeLeft = id.toggle(sidebars.activeLeft))
                ToolWindowSide.Right -> sidebars.copy(activeRight = id.toggle(sidebars.activeRight))
            }
        }
    }
    override suspend fun select(id: ToolWindowId) {
        selections.update { sidebars ->
            when (id.side) {
                ToolWindowSide.Left -> sidebars.copy(activeLeft = id)
                ToolWindowSide.Right -> sidebars.copy(activeRight = id)
            }
        }
    }
    override suspend fun collapse(side: ToolWindowSide) {
        selections.update { current ->
            when (side) {
                ToolWindowSide.Left -> current.copy(activeLeft = null)
                ToolWindowSide.Right -> current.copy(activeRight = null)
            }
        }
    }
    override suspend fun resizeLeft(columns: Int) { global.resizeSidebar(ToolWindowSide.Left, columns.toDouble()) }
    override suspend fun resizeRight(columns: Int) { global.resizeSidebar(ToolWindowSide.Right, columns.toDouble()) }
}
