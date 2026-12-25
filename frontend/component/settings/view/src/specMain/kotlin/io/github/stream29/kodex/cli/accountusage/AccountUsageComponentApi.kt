package io.github.stream29.kodex.cli.accountusage

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.accountusage.AccountUsageState

/** Every DTO branch is rendered without fabricating zeroes or crossing into reset ownership. */
@Composable
public expect fun AccountUsageContent(
    state: AccountUsageState,
    onRefresh: (() -> Unit)?,
    onUseReset: (() -> Unit)?,
): Unit
