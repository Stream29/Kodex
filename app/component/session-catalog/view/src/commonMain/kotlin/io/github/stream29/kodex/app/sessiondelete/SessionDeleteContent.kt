package io.github.stream29.kodex.app.sessiondelete

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

@Composable
public actual fun SessionDeleteContent(
    viewModel: SessionDeleteViewModel,
    onCancel: () -> Unit,
    onResult: (Boolean) -> Unit,
    onFailure: (Throwable) -> Unit,
    frame: @Composable (content: @Composable () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val currentOnResult by rememberUpdatedState(onResult)
    val report by rememberUpdatedState(onFailure)
    val id = viewModel.rootAgentId.value
    val title = viewModel.name?.takeIf { it.isNotBlank() } ?: "Session $id"
    var deleting by remember(viewModel) { mutableStateOf(false) }
    var notDeleted by remember(viewModel) { mutableStateOf(false) }
    DisposableEffect(viewModel) { onDispose(viewModel::close) }
    frame {
        UiColumn {
            UiText("Delete $title?", UiTextRole.Title)
            UiText("This removes Kodex's session record and history, not workspace files.", UiTextRole.Supporting)
            if (notDeleted) {
                UiText("Session #$id was not deleted. It may no longer exist.", UiTextRole.Error)
            }
            UiActions {
                UiAction("Cancel", onClick = onCancel, autoFocus = true)
                UiAction("Delete", role = UiActionRole.Destructive, enabled = !deleting, onClick = {
                    if (!deleting && viewModel.isActive) {
                        deleting = true
                        notDeleted = false
                        scope.launch {
                            try {
                                val result = viewModel.delete()
                                if (viewModel.isActive) {
                                    notDeleted = !result
                                    currentOnResult(result)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                report(failure)
                            } finally { deleting = false }
                        }
                    }
                })
            }
        }
    }
}
