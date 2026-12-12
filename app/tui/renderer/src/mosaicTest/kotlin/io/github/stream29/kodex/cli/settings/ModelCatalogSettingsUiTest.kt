package io.github.stream29.kodex.cli.settings

import com.jakewharton.mosaic.testing.runMosaicTest
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsState
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import io.github.stream29.kodex.cli.modelcatalog.ModelCatalogStatusContent
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import kotlin.test.assertTrue
import kotlin.time.Instant

val modelCatalogSettingsUiTest by testSuite {
    test("renders distinct fallback vs last-successful remote messaging on failure and cooldown detail") {
        val ts = Instant.parse("2026-12-07T02:00:00Z")
        runMosaicTest {
            val builtInFailure = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    ModelCatalogStatusContent(
                        state = ModelCatalogSettingsState(
                            status = ModelCatalogStatus(
                                source = ModelCatalogSource.BuiltIn,
                                modelCount = 12,
                                lastAttempt = ModelCatalogAttemptDiagnostic(
                                    attemptedAt = ts,
                                    succeeded = false,
                                    failureReason = ModelCatalogFailureReason.HttpStatus,
                                    httpStatus = 403,
                                ),
                            ),
                        ),
                        onRefresh = {},
                    )
                }
            }
            assertTrue("Built-in fallback (12 models)" in builtInFailure, builtInFailure)
            assertTrue("HTTP 403" in builtInFailure, builtInFailure)
            assertTrue("using built-in fallback" in builtInFailure.replace("\n", ""), builtInFailure)
            assertTrue("Refresh model list" in builtInFailure, builtInFailure)
        }

        runMosaicTest {
            val remoteRetainedFailure = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    ModelCatalogStatusContent(
                        state = ModelCatalogSettingsState(
                            status = ModelCatalogStatus(
                                source = ModelCatalogSource.Remote,
                                modelCount = 12,
                                lastSucceededAt = ts,
                                lastAttempt = ModelCatalogAttemptDiagnostic(
                                    attemptedAt = Instant.parse("2026-12-07T02:15:00Z"),
                                    succeeded = false,
                                    failureReason = ModelCatalogFailureReason.Timeout,
                                ),
                            ),
                        ),
                        onRefresh = {},
                    )
                }
            }
            assertTrue("Current account remote (12 models)" in remoteRetainedFailure, remoteRetainedFailure)
            assertTrue("timed out" in remoteRetainedFailure, remoteRetainedFailure)
            assertTrue("using last successful catalog" in remoteRetainedFailure.replace("\n", ""), remoteRetainedFailure)
        }

        runMosaicTest {
            val cooldownText = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    ModelCatalogStatusContent(
                        state = ModelCatalogSettingsState(
                            status = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = 12),
                            lastRefreshOutcome = ModelCatalogRefreshOutcome.Cooldown,
                            retryAfterAt = Instant.parse("2026-12-07T02:16:00Z"),
                        ),
                        onRefresh = {},
                    )
                }
            }
            val retryAt = io.github.stream29.kodex.cli.components.formatPopupTimestamp(
                Instant.parse("2026-12-07T02:16:00Z"), kotlinx.datetime.TimeZone.currentSystemDefault(),
            )
            assertTrue("Refresh cooling down; retry after $retryAt." in cooldownText, cooldownText)
        }
    }
}
