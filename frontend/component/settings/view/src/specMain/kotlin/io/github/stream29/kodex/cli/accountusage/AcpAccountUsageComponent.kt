package io.github.stream29.kodex.cli.accountusage

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState

@Composable
public expect fun AcpAccountUsageContent(
    state: AcpAccountUsageState,
    onRefresh: () -> Unit,
    showHeading: Boolean = true,
)
