package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarLocalSeed
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarWidthRequests
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.settings.MinimumSidebarWidthColumns
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

/** Pure in-memory dual-sidebar selections; never serialized over RPC or stored in cloud settings. */
internal data class LocalSidebarSelections(
    val activeLeft: ToolWindowId? = null,
    val activeRight: ToolWindowId? = null,
) {
    init {
        require(activeLeft == null || activeLeft.side == ToolWindowSide.Left)
        require(activeRight == null || activeRight.side == ToolWindowSide.Right)
    }
}

internal fun createSidebarSettingsViewModel(
    global: RpcGlobalSettings,
    scope: CoroutineScope,
    initialized: Boolean,
    initialSeed: SidebarLocalSeed? = null,
): SidebarSettingsViewModel = SidebarSettingsViewModelImpl(global, scope, initialized, initialSeed)

/** Host-local sidebar state; optionally seeded or restored locally without cloud settings. */
internal class SidebarSettingsViewModelImpl(
    private val global: RpcGlobalSettings,
    scope: CoroutineScope,
    viewportInitialized: Boolean,
    initialSeed: SidebarLocalSeed? = null,
) : SidebarSettingsViewModel {
    private val selections = MutableStateFlow(
        LocalSidebarSelections(initialSeed?.activeLeft, initialSeed?.activeRight),
    )
    private var leftWidthInitialized: Boolean = viewportInitialized
    private var rightWidthInitialized: Boolean = viewportInitialized
    private var hasPersistedLeftWidth: Boolean = false
    private var hasPersistedRightWidth: Boolean = false
    private var selectionsTouchedByUser: Boolean = false
    private var widthsTouchedByUser: Boolean = false
    private val mutableLocalPersistenceState = MutableStateFlow<SidebarLocalSeed?>(null)

    init {
        applySeedWidths(initialSeed)
    }

    private fun applySeedWidths(seed: SidebarLocalSeed?) {
        if (seed == null) return
        val minWidth = MinimumSidebarWidthColumns.toDouble()
        val left = seed.leftColumns?.coerceAtLeast(minWidth)
        val right = seed.rightColumns?.coerceAtLeast(minWidth)
        if (left != null && right != null) {
            leftWidthInitialized = true
            rightWidthInitialized = true
            hasPersistedLeftWidth = true
            hasPersistedRightWidth = true
            global.resizeSidebars(left, right)
        } else {
            if (left != null) {
                leftWidthInitialized = true
                hasPersistedLeftWidth = true
                global.resizeSidebar(ToolWindowSide.Left, left)
            }
            if (right != null) {
                rightWidthInitialized = true
                hasPersistedRightWidth = true
                global.resizeSidebar(ToolWindowSide.Right, right)
            }
        }
    }

    private fun publishLocalPersistenceState() {
        val currentSelections = selections.value
        val currentWidths = global.requestedSidebarWidths.value
        mutableLocalPersistenceState.value = SidebarLocalSeed(
            activeLeft = currentSelections.activeLeft,
            activeRight = currentSelections.activeRight,
            leftColumns = currentWidths.left.takeIf { hasPersistedLeftWidth },
            rightColumns = currentWidths.right.takeIf { hasPersistedRightWidth },
        )
    }

    private fun project(values: LocalSidebarSelections, widths: Pair<Int, Int>): SidebarSettings =
        SidebarSettings(
            values.activeLeft,
            values.activeRight,
            widths.first.coerceAtLeast(MinimumSidebarWidthColumns),
            widths.second.coerceAtLeast(MinimumSidebarWidthColumns),
        )

    override val state: StateFlow<SidebarSettings> = combine(selections, global.sidebarWidths, ::project)
        .stateIn(scope, SharingStarted.Eagerly, project(selections.value, global.sidebarWidths.value))

    override val requestedWidths: StateFlow<SidebarWidthRequests> = global.requestedSidebarWidths

    override val localPersistenceState: StateFlow<SidebarLocalSeed?> = mutableLocalPersistenceState.asStateFlow()

    override fun resizeRequestedWidth(side: ToolWindowSide, columns: Double) {
        widthsTouchedByUser = true
        when (side) {
            ToolWindowSide.Left -> {
                leftWidthInitialized = true
                hasPersistedLeftWidth = true
            }
            ToolWindowSide.Right -> {
                rightWidthInitialized = true
                hasPersistedRightWidth = true
            }
        }
        global.resizeSidebar(side, columns.coerceAtLeast(MinimumSidebarWidthColumns.toDouble()))
        publishLocalPersistenceState()
    }

    override fun initializeViewport(columns: Int) {
        if (leftWidthInitialized && rightWidthInitialized) return
        require(columns >= 0)
        val quarter = (columns / 4).toDouble()
        val current = global.requestedSidebarWidths.value
        val nextLeft = if (leftWidthInitialized) current.left else quarter
        val nextRight = if (rightWidthInitialized) current.right else quarter
        leftWidthInitialized = true
        rightWidthInitialized = true
        global.resizeSidebars(nextLeft, nextRight)
    }

    override fun restoreLocalState(seed: SidebarLocalSeed, onlyIfUntouched: Boolean) {
        if (!onlyIfUntouched || !selectionsTouchedByUser) {
            selections.value = LocalSidebarSelections(seed.activeLeft, seed.activeRight)
        }
        if (!onlyIfUntouched || !widthsTouchedByUser) {
            applySeedWidths(seed)
        }
        if (onlyIfUntouched && mutableLocalPersistenceState.value != null) {
            publishLocalPersistenceState()
        }
    }

    private fun updateSelection(
        side: ToolWindowSide,
        transform: (ToolWindowId?) -> ToolWindowId?,
    ) {
        selectionsTouchedByUser = true
        selections.update { current ->
            when (side) {
                ToolWindowSide.Left -> current.copy(activeLeft = transform(current.activeLeft))
                ToolWindowSide.Right -> current.copy(activeRight = transform(current.activeRight))
            }
        }
        publishLocalPersistenceState()
    }

    override suspend fun toggle(id: ToolWindowId) {
        updateSelection(id.side, id::toggle)
    }

    override suspend fun select(id: ToolWindowId) {
        updateSelection(id.side) { id }
    }

    override suspend fun collapse(side: ToolWindowSide) {
        updateSelection(side) { null }
    }

    override suspend fun resizeLeft(columns: Int) {
        require(columns >= 0)
        resizeRequestedWidth(ToolWindowSide.Left, columns.toDouble())
    }

    override suspend fun resizeRight(columns: Int) {
        require(columns >= 0)
        resizeRequestedWidth(ToolWindowSide.Right, columns.toDouble())
    }
}
