package io.github.stream29.kodex.cli.newsessiondefaults

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.settings.contract.NewSessionSettingsViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer

public enum class DefaultsChoiceField { DefaultEnvironment, Provider, Model, Reasoning, ServiceTier }

/** Default environment, provider, and questions, plus model parameters for Responses. */
@Composable
public expect fun NewSessionDefaultsContent(
    viewModel: NewSessionSettingsViewModel,
    renderer: SettingsRenderer,
): Unit
