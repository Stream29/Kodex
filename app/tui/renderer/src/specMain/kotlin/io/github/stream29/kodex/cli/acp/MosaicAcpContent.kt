package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.app.acp.AcpCatalogViewModel
import io.github.stream29.kodex.app.acp.AcpHistoryIndexViewModel
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.acp.NewAcpSessionViewModel
import io.github.stream29.kodex.cli.components.LazyListState
import io.github.stream29.kodex.cli.settings.NewLineKey

/** Borrows the Application-owned ACP catalog. Delete requires local confirmation. */
@Composable
public expect fun MosaicAcpCatalog(viewModel: AcpCatalogViewModel, selected: AcpSessionId?, columns: Int): Unit

/** Borrows the exact tab; [history] is retained by the TUI host while that tab is open. */
@Composable
public expect fun MosaicAcpSession(
    viewModel: AcpSessionTabViewModel,
    history: LazyListState,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    onOpenSettings: () -> Unit,
): Unit

/** Widget state retained by the host for the exact ACP History Index child while its tab is open. */
@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@Stable
public expect class MosaicAcpHistoryIndexState()

/** Shows an anchored preview on the shared application popup host. */
@Composable
public expect fun BoxScope.MosaicAcpHistoryIndexPreview(
    viewModel: AcpHistoryIndexViewModel,
    state: MosaicAcpHistoryIndexState,
    contentColumns: Int,
    contentRows: Int,
): Unit

/** Edits the reusable creation draft without creating or owning a session locally. */
@Composable
public expect fun MosaicNewAcpSession(
    viewModel: NewAcpSessionViewModel,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
): Unit
