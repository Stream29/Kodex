package io.github.stream29.kodex.cli.newsessiondefaults

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.settings.contract.NewSessionSettingsViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer

public enum class DefaultsChoiceField { DefaultEnvironment, DefaultRunner, Provider, Model, Reasoning, ServiceTier, Questions }

/** Default environment, runner, and questions, plus model parameters for Responses. */
@Composable
public expect fun NewSessionDefaultsContent(
    viewModel: NewSessionSettingsViewModel,
    renderer: SettingsRenderer,
): Unit
