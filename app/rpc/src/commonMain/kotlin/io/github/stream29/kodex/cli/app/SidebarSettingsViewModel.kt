package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.SidebarLocalSeed
import io.github.stream29.kodex.app.application.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.app.application.contract.SidebarWidthRequests
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.settings.MinimumSidebarWidthColumns
import io.github.stream29.kodex.cli.settings.SidebarSettings
import io.github.stream29.kodex.cli.settings.ToolWindowId
import io.github.stream29.kodex.cli.settings.ToolWindowSide
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlin.math.roundToInt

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

internal interface SidebarWidthHost {
    val requestedWidths: StateFlow<SidebarWidthRequests>
    val wholeColumnWidths: StateFlow<Pair<Int, Int>>
    fun resizeSidebar(side: ToolWindowSide, columns: Double)
    fun resizeSidebars(left: Double, right: Double)
}

internal fun RpcGlobalSettings.asSidebarWidthHost(): SidebarWidthHost = object : SidebarWidthHost {
    override val requestedWidths: StateFlow<SidebarWidthRequests> get() = requestedSidebarWidths
    override val wholeColumnWidths: StateFlow<Pair<Int, Int>> get() = sidebarWidths
    override fun resizeSidebar(side: ToolWindowSide, columns: Double) = this@asSidebarWidthHost.resizeSidebar(side, columns)
    override fun resizeSidebars(left: Double, right: Double) = this@asSidebarWidthHost.resizeSidebars(left, right)
}

internal fun createSidebarSettingsViewModel(
    global: RpcGlobalSettings,
    scope: CoroutineScope,
    initialized: Boolean,
    initialSeed: SidebarLocalSeed? = null,
): SidebarSettingsViewModel = SidebarSettingsViewModelImpl(global.asSidebarWidthHost(), scope, initialized, initialSeed)

internal fun createLocalSidebarSettingsViewModel(
    scope: CoroutineScope,
    applicationWidth: Int? = null,
    initialSeed: SidebarLocalSeed? = null,
): SidebarSettingsViewModel {
    require(applicationWidth == null || applicationWidth >= 0)
    val initialWidth = ((applicationWidth ?: 0) / 4).toDouble()
    val widthHost = InMemorySidebarWidthHost(SidebarWidthRequests(initialWidth, initialWidth))
    return SidebarSettingsViewModelImpl(widthHost, scope, applicationWidth != null, initialSeed)
}

/** Host-local sidebar state; optionally seeded or restored locally without cloud settings. */
internal class SidebarSettingsViewModelImpl(
    private val widthHost: SidebarWidthHost,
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
            widthHost.resizeSidebars(left, right)
        } else {
            if (left != null) {
                leftWidthInitialized = true
                hasPersistedLeftWidth = true
                widthHost.resizeSidebar(ToolWindowSide.Left, left)
            }
            if (right != null) {
                rightWidthInitialized = true
                hasPersistedRightWidth = true
                widthHost.resizeSidebar(ToolWindowSide.Right, right)
            }
        }
    }

    private fun publishLocalPersistenceState() {
        val currentSelections = selections.value
        val currentWidths = widthHost.requestedWidths.value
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

    override val state: StateFlow<SidebarSettings> = combine(selections, widthHost.wholeColumnWidths, ::project)
        .stateIn(scope, SharingStarted.Eagerly, project(selections.value, widthHost.wholeColumnWidths.value))

    override val requestedWidths: StateFlow<SidebarWidthRequests> = widthHost.requestedWidths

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
        widthHost.resizeSidebar(side, columns.coerceAtLeast(MinimumSidebarWidthColumns.toDouble()))
        publishLocalPersistenceState()
    }

    override fun initializeViewport(columns: Int) {
        if (leftWidthInitialized && rightWidthInitialized) return
        require(columns >= 0)
        val quarter = (columns / 4).toDouble()
        val current = widthHost.requestedWidths.value
        val nextLeft = if (leftWidthInitialized) current.left else quarter
        val nextRight = if (rightWidthInitialized) current.right else quarter
        leftWidthInitialized = true
        rightWidthInitialized = true
        widthHost.resizeSidebars(nextLeft, nextRight)
    }

    override fun restoreLocalState(seed: SidebarLocalSeed, onlyIfUntouched: Boolean) {
        if (!onlyIfUntouched || !selectionsTouchedByUser) {
            selections.value = LocalSidebarSelections(seed.activeLeft, seed.activeRight)
        }
        if (!onlyIfUntouched || !widthsTouchedByUser) {
            applySeedWidths(seed)
        }
    }

    override suspend fun toggle(id: ToolWindowId) {
        selectionsTouchedByUser = true
        selections.update { sidebars ->
            when (id.side) {
                ToolWindowSide.Left -> sidebars.copy(activeLeft = id.toggle(sidebars.activeLeft))
                ToolWindowSide.Right -> sidebars.copy(activeRight = id.toggle(sidebars.activeRight))
            }
        }
        publishLocalPersistenceState()
    }

    override suspend fun select(id: ToolWindowId) {
        selectionsTouchedByUser = true
        selections.update { sidebars ->
            when (id.side) {
                ToolWindowSide.Left -> sidebars.copy(activeLeft = id)
                ToolWindowSide.Right -> sidebars.copy(activeRight = id)
            }
        }
        publishLocalPersistenceState()
    }

    override suspend fun collapse(side: ToolWindowSide) {
        selectionsTouchedByUser = true
        selections.update { current ->
            when (side) {
                ToolWindowSide.Left -> current.copy(activeLeft = null)
                ToolWindowSide.Right -> current.copy(activeRight = null)
            }
        }
        publishLocalPersistenceState()
    }

    override suspend fun resizeLeft(columns: Int) {
        require(columns >= 0)
        widthsTouchedByUser = true
        leftWidthInitialized = true
        hasPersistedLeftWidth = true
        widthHost.resizeSidebar(ToolWindowSide.Left, columns.coerceAtLeast(MinimumSidebarWidthColumns).toDouble())
        publishLocalPersistenceState()
    }

    override suspend fun resizeRight(columns: Int) {
        require(columns >= 0)
        widthsTouchedByUser = true
        rightWidthInitialized = true
        hasPersistedRightWidth = true
        widthHost.resizeSidebar(ToolWindowSide.Right, columns.coerceAtLeast(MinimumSidebarWidthColumns).toDouble())
        publishLocalPersistenceState()
    }
}

private class InMemorySidebarWidthHost(initial: SidebarWidthRequests) : SidebarWidthHost {
    private val widths = MutableStateFlow(initial)
    override val requestedWidths: StateFlow<SidebarWidthRequests> = widths.asStateFlow()
    override val wholeColumnWidths: StateFlow<Pair<Int, Int>> = LiveWholeColumnWidths(requestedWidths)

    override fun resizeSidebar(side: ToolWindowSide, columns: Double) {
        require(columns.isFinite() && columns >= 0)
        widths.update {
            when (side) {
                ToolWindowSide.Left -> it.copy(left = columns)
                ToolWindowSide.Right -> it.copy(right = columns)
            }
        }
    }

    override fun resizeSidebars(left: Double, right: Double) {
        require(left.isFinite() && left >= 0 && right.isFinite() && right >= 0)
        widths.value = SidebarWidthRequests(left, right)
    }
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class LiveWholeColumnWidths(
    private val source: StateFlow<SidebarWidthRequests>,
) : StateFlow<Pair<Int, Int>> {
    private fun SidebarWidthRequests.project() = left.roundToInt() to right.roundToInt()
    override val value: Pair<Int, Int> get() = source.value.project()
    override val replayCache: List<Pair<Int, Int>> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<Pair<Int, Int>>): Nothing {
        source.map { it.project() }.distinctUntilChanged().collect(collector)
        error("Sidebar widths flow cannot complete.")
    }
}
