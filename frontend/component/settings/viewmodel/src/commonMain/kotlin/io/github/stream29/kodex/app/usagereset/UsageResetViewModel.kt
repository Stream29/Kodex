package io.github.stream29.kodex.app.usagereset

import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.UsageResetOption
import io.github.stream29.kodex.app.settings.contract.UsageResetRequest
import io.github.stream29.kodex.app.settings.contract.UsageResetState
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.app.settings.contract.snapshotOrNull
import io.github.stream29.kodex.app.usagereset.contract.UsageResetDependencies
import io.github.stream29.kodex.app.usagereset.contract.UsageResetViewModel
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createUsageResetViewModel(
    dependencies: UsageResetDependencies,
    ownerScope: CoroutineScope,
): UsageResetViewModel = DefaultUsageResetViewModel(dependencies, ownerScope)

private class DefaultUsageResetViewModel(
    private val dependencies: UsageResetDependencies,
    ownerScope: CoroutineScope,
) : UsageResetViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val local = CoroutineScope(ownerScope.coroutineContext + owner)
    private val mutable = MutableStateFlow<UsageResetState>(UsageResetState.Hidden)
    override val state: StateFlow<UsageResetState> = mutable.asStateFlow()
    private var operationActive = false
    private var choicesRefreshing = false
    private var generation = 0L

    init {
        owner.invokeOnCompletion { mutable.value = UsageResetState.Hidden }
    }

    override fun show() {
        if (!owner.isActive || operationActive) return
        generation++
        val usage = dependencies.usage.value
        val credits = usage.snapshotOrNull()?.resetCredits
        val options = credits?.credits.orEmpty().filter { it.id.isNotBlank() }.map { credit ->
            UsageResetOption(
                credit.id,
                credit.title?.takeIf { it.isNotBlank() } ?: "Full reset",
                credit.description?.takeIf { it.isNotBlank() } ?: "Reset current usage limits.",
                credit.expiresAt,
            )
        }
        mutable.value = if (options.isEmpty()) {
            val message = (usage as? SettingsAccountUsageState.Failed)?.message
            if (message == null) UsageResetState.PreparationFailed
            else UsageResetState.PreparationFailedWithDiagnostic(message)
        }
        else UsageResetState.Choosing(
            UsageResetRequest(
                (credits?.availableCount ?: options.size.toLong()).coerceAtLeast(options.size.toLong()),
                options,
            ),
        )
    }

    override fun select(creditId: String) {
        if (!owner.isActive || operationActive || creditId.isBlank()) return
        val choosing = mutable.value as? UsageResetState.Choosing ?: return
        val option = choosing.request.options.singleOrNull { it.creditId == creditId } ?: return
        mutable.value = UsageResetState.Confirming(option)
    }

    override fun confirm(expected: UsageResetState.Confirming) {
        if (!owner.isActive || operationActive || mutable.value !== expected) return
        val creditId = expected.option.creditId
        operationActive = true
        mutable.value = UsageResetState.Consuming(expected.option)
        local.launch {
            val result = try {
                val outcome = dependencies.consume(creditId)
                currentCoroutineContext().ensureActive()
                if (!owner.isActive) return@launch
                UsageResetState.Completed(outcome)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (!owner.isActive) return@launch
                UsageResetState.ConsumeFailed(
                    expected.option,
                    diagnostic = failure.settingsDiagnostic("Use reset"),
                    notApplied = failure.resetNotApplied(),
                )
            } finally {
                operationActive = false
            }
            mutable.value = result
            if (result !is UsageResetState.ConsumeFailed) return@launch
            currentCoroutineContext().ensureActive()
            if (!owner.isActive) return@launch
            try {
                dependencies.refreshUsage()
                currentCoroutineContext().ensureActive()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (owner.isActive && mutable.value === result) {
                    mutable.value = result.copy(refreshDiagnostic = failure.settingsDiagnostic("Refresh usage"))
                }
            }
        }
    }

    override fun back() {
        if (mutable.value is UsageResetState.Confirming) show()
    }

    override fun retry() {
        if (mutable.value is UsageResetState.ConsumeFailed) show()
    }

    override fun refreshChoices() {
        if (!owner.isActive || operationActive || choicesRefreshing) return
        val previous = mutable.value
        if (previous !== UsageResetState.PreparationFailed &&
            previous !is UsageResetState.PreparationFailedWithDiagnostic
        ) return
        choicesRefreshing = true
        val expectedGeneration = generation
        local.launch {
            try {
                dependencies.refreshUsage()
                currentCoroutineContext().ensureActive()
                if (owner.isActive && generation == expectedGeneration) show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (owner.isActive && generation == expectedGeneration) {
                    mutable.value = UsageResetState.PreparationFailedWithDiagnostic(
                        failure.settingsDiagnostic("Refresh usage"),
                    )
                }
            } finally {
                choicesRefreshing = false
            }
        }
    }

    override fun dismiss() {
        if (!owner.isActive || operationActive) return
        generation++
        mutable.value = UsageResetState.Hidden
    }

    override fun close() {
        generation++
        owner.cancel()
        mutable.value = UsageResetState.Hidden
    }
}

private fun Throwable.resetNotApplied(): Boolean =
    when (val failure = (this as? BusinessCallException)?.failure) {
        BusinessCallFailure.NotSent -> true
        is BusinessCallFailure.Reported -> failure.error.effect == BusinessEffect.NotApplied &&
            (failure.error.code == BusinessErrorCode.USAGE_RESET_NOT_AVAILABLE ||
                failure.error.code == BusinessErrorCode.CREDENTIAL_NOT_FOUND)
        else -> false
    }
