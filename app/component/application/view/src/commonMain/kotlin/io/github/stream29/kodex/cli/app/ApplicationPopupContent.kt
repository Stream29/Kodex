package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.workingdirectory.contract.TargetDirectoryViewModel
import io.github.stream29.kodex.cli.settings.McpSettingsEffects
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun ApplicationPopupContent(
    viewModel: ApplicationViewModel,
    popup: ApplicationPopupState,
    renderer: ApplicationPopupRenderer,
    onOperationFailure: (Throwable) -> Unit,
    openMcpUrl: suspend (String) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onOperationFailure)
    val settingsOwner = when (popup) {
        is ApplicationPopupState.Settings -> popup
        is ApplicationPopupState.Login -> popup.returnTo
        else -> null
    }
    if (settingsOwner != null) key(PopupOwnerKey(settingsOwner)) {
        McpSettingsEffects(settingsOwner.viewModel.global.mcpSettings, openMcpUrl)
    }
    key(PopupOwnerKey(popup)) {
        when (popup) {
            ApplicationPopupState.Closed -> Unit
            is ApplicationPopupState.Settings -> renderer.Settings(
                popup.viewModel,
                onClose = { viewModel.dismissPopup(popup) },
                onLogin = { target ->
                    scope.launch {
                        try { viewModel.openLoginPopup(popup, target) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Throwable) { report(failure) }
                    }
                },
            )
            is ApplicationPopupState.RenameSession -> renderer.Rename(
                popup.viewModel, onClose = { viewModel.dismissPopup(popup) }, onFailure = { report(it) },
            )
            is ApplicationPopupState.DeleteSession -> renderer.Delete(popup.viewModel, { report(it) }) { viewModel.dismissPopup(popup) }
            is ApplicationPopupState.Login -> renderer.Login(popup.viewModel) { viewModel.dismissPopup(popup) }
            is ApplicationPopupState.WorkingDirectory -> renderer.Directory(
                popup.viewModel,
                onManageAcpClients = if (popup.viewModel is TargetDirectoryViewModel && viewModel.newSession.supportsAcp) ({
                    scope.launch {
                        if (viewModel.popup.value === popup) {
                            try { viewModel.openSettingsPopup(null, SettingsPage.Providers) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { report(failure) }
                        }
                    }
                }) else null,
                onClose = { viewModel.dismissPopup(popup) },
            )
        }
    }
}

private class PopupOwnerKey(private val owner: Any) {
    override fun equals(other: Any?): Boolean = other is PopupOwnerKey && other.owner === owner
    override fun hashCode(): Int = 0
}
