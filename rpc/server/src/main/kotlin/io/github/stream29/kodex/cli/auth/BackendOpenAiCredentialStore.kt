@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.auth

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.server.globalRejection
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

internal class BackendOpenAiCredentialStore internal constructor(
    owner: CoroutineScope,
    private val repository: OpenAiCredentialRepository,
    private val selectedCredentialId: StateFlow<String?>,
    private val loginClient: OpenAiLoginClient,
    private val clock: Clock,
    private val waitMaintenance: suspend () -> Unit = { delay(1.minutes) },
) : OpenAiAuthStore, AutoCloseable {
    private val childScope = owner.supervisorChildScope()
    private val writes = Mutex()
    private val loadedRecords = linkedMapOf<String, StoredOpenAiCredential>()
    private var initialLoaded = false

    override val state: StateFlow<OpenAiAuthState>
        field = MutableStateFlow<OpenAiAuthState>(OpenAiAuthState.Unavailable.NotLoaded)

    private val mutableCredentials = MutableStateFlow<List<CloudOpenAiCredentialSummary>>(emptyList())
    val credentials: StateFlow<List<CloudOpenAiCredentialSummary>> = mutableCredentials.asStateFlow()

    internal suspend fun start() {
        syncFromRepository()
        childScope.launch {
            selectedCredentialId.collect {
                writes.withLock {
                    publishCurrentLocked()
                }
            }
        }
        childScope.launch {
            while (currentCoroutineContext().isActive) {
                try {
                    refreshAllDue()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    CredentialStoreLogger.warn { "Authentication maintenance sweep failed; retrying next cycle." }
                }
                waitMaintenance()
            }
        }
    }

    internal suspend fun validateLoginTarget(target: OpenAiOAuthTarget) {
        childScope.ensureActive()
        when (target) {
            is OpenAiOAuthTarget.CreateNew -> {
                val explicitLabel = target.label?.trim()
                if (explicitLabel != null && repository.findByLabel(explicitLabel) != null) {
                    throw globalRejection(
                        BusinessErrorCode.CREDENTIAL_LABEL_CONFLICT,
                        "An OpenAI credential named '$explicitLabel' already exists.",
                    )
                }
            }
            is OpenAiOAuthTarget.Relogin -> {
                if (repository.findById(target.credentialId) == null) {
                    throw globalRejection(
                        BusinessErrorCode.CREDENTIAL_NOT_FOUND,
                        "OpenAI credential '${target.credentialId}' does not exist.",
                    )
                }
            }
        }
    }

    internal suspend fun commitLogin(
        target: OpenAiOAuthTarget,
        tokens: OpenAiSubscriptionTokens,
    ): StoredOpenAiCredential {
        childScope.ensureActive()
        currentCoroutineContext().ensureActive()
        val now = clock.now()
        val payload = CredentialWritePayload.fromTokens(tokens, now)
        val committed = when (target) {
            is OpenAiOAuthTarget.CreateNew -> createWithResolvedLabel(target.label?.trim(), payload, now)
            is OpenAiOAuthTarget.Relogin -> repository.commitRelogin(target.credentialId, payload, now)
                ?: throw IllegalStateException("The target credential no longer exists.")
        }
        syncFromRepository()
        return committed
    }

    internal suspend fun rename(id: String, newLabel: String): CloudOpenAiCredentialSummary {
        childScope.ensureActive()
        val trimmed = newLabel.trim()
        if (id.isBlank() || trimmed.isBlank()) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Credential id and label must not be blank.")
        }
        val result = repository.rename(id, trimmed, clock.now())
        syncFromRepository()
        return when (result) {
            is RenameCredentialResult.Success -> result.record.toSummary()
            RenameCredentialResult.NotFound ->
                throw globalRejection(BusinessErrorCode.CREDENTIAL_NOT_FOUND, "Credential '$id' does not exist.")
            RenameCredentialResult.LabelConflict ->
                throw globalRejection(BusinessErrorCode.CREDENTIAL_LABEL_CONFLICT, "A credential named '$trimmed' already exists.")
        }
    }

    internal suspend fun remove(id: String) {
        childScope.ensureActive()
        if (id.isBlank()) return
        repository.delete(id)
        syncFromRepository()
    }

    internal suspend fun syncFromRepository() {
        val rows = repository.listAll()
        writes.withLock {
            initialLoaded = true
            loadedRecords.clear()
            rows.forEach { loadedRecords[it.id] = it }
            publishCurrentLocked()
        }
    }

    internal suspend fun refreshAllDue() {
        val rows = repository.listAll()
        val now = clock.now()
        for (record in rows) {
            currentCoroutineContext().ensureActive()
            val refreshAt = subscriptionRefreshAt(record.tokens, record.lastRefreshAt)
            val isDue = record.status == CloudOpenAiCredentialStatus.RefreshFailed || refreshAt <= now
            if (!isDue) continue

            val activeAuth = record.toActiveSubscriptionAuth()
            when (val refreshedResponse = loginClient.refreshSubscriptionTokens(record.tokens.refreshToken)) {
                is OpenAiResult.Success -> {
                    val refreshedAt = clock.now()
                    val rotated = activeAuth.refreshed(refreshedResponse.value, refreshedAt)
                    val payload = CredentialWritePayload.fromTokens(rotated.tokens, refreshedAt)
                    // CAS on generation: discards stale refresh if Relogin or Delete happened concurrently.
                    repository.commitRefresh(
                        id = record.id,
                        expectedGeneration = record.generation,
                        payload = payload,
                        now = refreshedAt,
                    )
                }
                is OpenAiResult.Failure -> {
                    CredentialStoreLogger.warn {
                        "Authentication refresh failed for credential '${record.id}': ${refreshedResponse.error.message}"
                    }
                    repository.markRefreshFailed(
                        id = record.id,
                        expectedGeneration = record.generation,
                        error = sanitizeRefreshError(refreshedResponse.error),
                        failedAt = clock.now(),
                    )
                }
            }
        }
        syncFromRepository()
    }

    override fun close() {
        childScope.cancel()
    }

    private suspend fun createWithResolvedLabel(
        explicitLabel: String?,
        payload: CredentialWritePayload,
        now: kotlin.time.Instant,
    ): StoredOpenAiCredential {
        val id = Uuid.random().toString()
        if (explicitLabel != null) {
            return when (val result = repository.createNew(id, explicitLabel, payload, now)) {
                is CreateCredentialResult.Success -> result.record
                CreateCredentialResult.LabelConflict ->
                    throw IllegalStateException("An OpenAI credential named '$explicitLabel' already exists.")
            }
        }
        val base = payload.email?.takeIf(String::isNotBlank)
            ?: payload.accountId?.takeIf(String::isNotBlank)
            ?: "chatgpt"
        val candidates = sequenceOf(
            base,
            "$base (${id.take(4)})",
            "$base (${id.take(8)})",
            "$base-$id",
        )
        for (candidate in candidates) {
            when (val result = repository.createNew(id, candidate, payload, now)) {
                is CreateCredentialResult.Success -> return result.record
                CreateCredentialResult.LabelConflict -> continue
            }
        }
        throw IllegalStateException("Could not allocate a unique label for the new credential.")
    }

    private fun publishCurrentLocked() {
        val sorted = loadedRecords.values.sortedWith(
            compareBy<StoredOpenAiCredential> { it.createdAt }.thenBy { it.id },
        )
        mutableCredentials.value = sorted.map(StoredOpenAiCredential::toSummary)
        state.value = evaluateAuthState(
            initialLoaded = initialLoaded,
            records = loadedRecords,
            activeCredentialId = selectedCredentialId.value,
        )
    }
}

internal fun evaluateAuthState(
    initialLoaded: Boolean,
    records: Map<String, StoredOpenAiCredential>,
    activeCredentialId: String?,
): OpenAiAuthState {
    if (!initialLoaded) return OpenAiAuthState.Unavailable.NotLoaded
    if (activeCredentialId.isNullOrBlank()) return OpenAiAuthState.Unavailable.NotSelected
    val record = records[activeCredentialId] ?: return OpenAiAuthState.Unavailable.CredentialsNotFound
    if (record.status == CloudOpenAiCredentialStatus.RefreshFailed) {
        return OpenAiAuthState.Unavailable.RefreshFailed
    }
    if (record.authMode != "chatgpt" && record.authMode != "chatgptAuthTokens") {
        return OpenAiAuthState.Unavailable.UnsupportedAuthMode
    }
    if (record.tokens.accessToken.isBlank()) {
        return OpenAiAuthState.Unavailable.InvalidCredentials
    }
    return OpenAiAuthState.Authenticated(record.toPublicAuthState())
}

private fun sanitizeRefreshError(error: OpenAiLoginError): String =
    error.message.trim().takeIf(String::isNotBlank)?.take(240)
        ?: "OpenAI token refresh failed with status ${error.statusCode}."

private val CredentialStoreLogger = KotlinLogging.logger {}
