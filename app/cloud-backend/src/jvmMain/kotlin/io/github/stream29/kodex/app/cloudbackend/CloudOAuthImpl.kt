@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.utils.oauthloopback.OAuthLoopbackListener
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val CloudMcpOAuthCallbackPath: String = "/oauth/mcp/callback"
internal const val CloudOpenAiOAuthCallbackPath: String = "/oauth/openai/callback"

public actual class CloudOAuthCallbackHub actual constructor() {
    private val registryMutex = Mutex()
    private val armedByKey = mutableMapOf<Pair<String, String>, HubOAuthListener>()

    public actual fun candidateRedirectUris(publicBaseUrl: String, target: OAuthTarget): List<String> {
        val base = publicBaseUrl.trimEnd('/')
        require(base.startsWith("https://") || base.startsWith("http://")) {
            "Cloud OAuth public base URL must use http:// or https://."
        }
        return when (target) {
            is OAuthTarget.Mcp -> listOf("$base$CloudMcpOAuthCallbackPath")
            is OAuthTarget.OpenAi -> listOf("$base$CloudOpenAiOAuthCallbackPath")
        }
    }

    public actual fun openListener(
        scope: CoroutineScope,
        target: OAuthTarget,
        candidates: List<String>,
    ): OAuthLoopbackListener {
        val parentJob = requireNotNull(scope.coroutineContext[Job]) {
            "Cloud OAuth callback listener scope requires a Job."
        }
        val redirectUri = candidates.firstOrNull { it.isNotBlank() }
            ?: throw IllegalArgumentException("At least one cloud OAuth redirect URI candidate is required.")
        val parsed = try {
            Url(redirectUri)
        } catch (failure: Throwable) {
            throw IllegalArgumentException("Invalid cloud OAuth redirect URI: $redirectUri", failure)
        }
        require(parsed.protocol.name in setOf("https", "http") && parsed.host.isNotBlank()) {
            "Cloud OAuth redirect URI must use http:// or https:// with a non-blank host."
        }
        require(parsed.user == null && parsed.password == null && parsed.parameters.isEmpty() && parsed.fragment.isEmpty()) {
            "Cloud OAuth redirect URI must not include credentials, query parameters, or fragments."
        }
        val normalizedPath = parsed.encodedPath.ifEmpty { "/" }
        return HubOAuthListener(
            hub = this,
            parentJob = parentJob,
            callbackPath = normalizedPath,
            redirectUri = redirectUri,
        )
    }

    internal suspend fun register(path: String, state: String, listener: HubOAuthListener) {
        registryMutex.withLock {
            val key = path to state
            check(key !in armedByKey) { "An OAuth callback listener is already armed for this state." }
            armedByKey[key] = listener
        }
    }

    internal suspend fun unregister(path: String, state: String?, listener: HubOAuthListener) {
        if (state == null) return
        registryMutex.withLock {
            val key = path to state
            if (armedByKey[key] === listener) {
                armedByKey.remove(key)
            }
        }
    }

    public actual suspend fun handleCallback(
        path: String,
        query: Map<String, List<String>>,
        rawQuery: String,
    ): Boolean {
        val stateValues = query["state"] ?: return false
        if (stateValues.size != 1) return false
        val state = stateValues.single()
        if (state.isBlank()) return false

        val codeValues = query["code"].orEmpty()
        val errorValues = query["error"].orEmpty()
        if (codeValues.size > 1 || errorValues.size > 1) return false
        val hasCode = codeValues.size == 1
        val hasError = errorValues.size == 1
        if (hasCode == hasError) return false
        val primaryValue = if (hasCode) codeValues.single() else errorValues.single()
        if (primaryValue.isBlank()) return false

        val listener = registryMutex.withLock {
            armedByKey[path to state]
        } ?: return false

        return listener.tryAccept(state = state, rawQuery = rawQuery)
    }
}

internal class HubOAuthListener(
    private val hub: CloudOAuthCallbackHub,
    private val parentJob: Job,
    private val callbackPath: String,
    override val redirectUri: String,
) : OAuthLoopbackListener {
    private val gate = Mutex()
    private val callback = CompletableDeferred<String>()
    private val waitClaimed = CompletableDeferred<Unit>()
    private var armedState: String? = null
    private var admit: suspend () -> Boolean = { true }
    private var claimed: Boolean = false
    private var closing: Boolean = false

    override suspend fun armStateWithAdmission(
        state: String,
        admit: suspend () -> Boolean,
    ) {
        require(state.isNotBlank()) { "OAuth state must not be blank." }
        var previousState: String? = null
        gate.withLock {
            currentCoroutineContext().ensureActive()
            check(parentJob.isActive && !closing && !claimed && !callback.isCompleted) {
                "Cloud OAuth callback listener is no longer available."
            }
            previousState = armedState
            this.armedState = state
            this.admit = admit
        }
        if (previousState != null && previousState != state) {
            hub.unregister(callbackPath, previousState, this)
        }
        try {
            hub.register(callbackPath, state, this)
        } catch (failure: Throwable) {
            gate.withLock {
                if (armedState == state) armedState = null
            }
            throw failure
        }
    }

    internal suspend fun tryAccept(state: String, rawQuery: String): Boolean {
        val accepted = gate.withLock {
            if (!parentJob.isActive || closing || claimed || callback.isCompleted) return@withLock false
            if (armedState != state) return@withLock false
            if (!admit()) return@withLock false
            claimed = true
            callback.complete("$redirectUri?$rawQuery")
            true
        }
        if (accepted) {
            hub.unregister(callbackPath, state, this)
        }
        return accepted
    }

    override suspend fun awaitCallback(): String {
        check(waitClaimed.complete(Unit)) { "Cloud OAuth callback wait already claimed." }
        return try {
            callback.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            throw IllegalStateException("Cloud OAuth callback listener failed.")
        }
    }

    override suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            val stateToUnregister = gate.withLock {
                closing = true
                val s = armedState
                armedState = null
                s
            }
            hub.unregister(callbackPath, stateToUnregister, this@HubOAuthListener)
            callback.cancel(CancellationException("Cloud OAuth callback listener closed."))
        }
    }
}

internal class KtorOpenAiDeviceAuthGateway(
    private val config: CloudOAuthOpenAiConfig,
    private val httpClient: HttpClient,
) : OpenAiDeviceAuthGateway {
    override suspend fun startDeviceAuth(): OpenAiDeviceAuthStartResponse {
        val body = buildJsonObject {
            put("client_id", config.clientId)
        }.toString()
        val response = httpClient.post(config.deviceAuthStartUrl) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val text = response.bodyAsText()
        if (response.status.value !in 200..299) {
            throw IllegalStateException("OpenAI device authorization start failed (HTTP ${response.status.value}).")
        }
        val root = Json.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalStateException("Invalid OpenAI device authorization start response.")
        val deviceAuthId = (root["device_auth_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing device_auth_id in OpenAI device authorization response.")
        val userCode = (root["user_code"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (root["usercode"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing user_code in OpenAI device authorization response.")
        val verificationUri = (root["verification_uri"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: config.verificationUri
        val intervalSeconds = (root["interval"] as? JsonPrimitive)?.let { prim ->
            prim.intOrNull ?: prim.contentOrNull?.toIntOrNull()
        }?.coerceAtLeast(1) ?: 5
        return OpenAiDeviceAuthStartResponse(
            deviceAuthId = deviceAuthId,
            userCode = userCode,
            verificationUri = verificationUri,
            intervalSeconds = intervalSeconds,
        )
    }

    override suspend fun pollDeviceAuth(
        deviceAuthId: String,
        userCode: String?,
    ): OpenAiDeviceAuthPollResponse {
        val body = buildJsonObject {
            put("device_auth_id", deviceAuthId)
            if (!userCode.isNullOrBlank()) {
                put("user_code", userCode)
            }
        }.toString()
        val response = httpClient.post(config.deviceAuthPollUrl) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val status = response.status.value
        val text = response.bodyAsText()
        if (status == 403 || status == 404) {
            return OpenAiDeviceAuthPollResponse(status = "pending")
        }
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (status in 200..299) {
            val hasAuthorizationCode = (root?.get("authorization_code") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
            val hasAccessToken = (root?.get("access_token") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
            val explicitStatus = (root?.get("status") as? JsonPrimitive)?.contentOrNull
            return when {
                hasAuthorizationCode || hasAccessToken || explicitStatus == "completed" ->
                    OpenAiDeviceAuthPollResponse(status = "completed")
                explicitStatus == "pending" ->
                    OpenAiDeviceAuthPollResponse(status = "pending")
                else ->
                    OpenAiDeviceAuthPollResponse(status = "failed", error = "Unexpected device auth poll response.")
            }
        }
        val errorCode = (root?.get("error") as? JsonPrimitive)?.contentOrNull
        if (errorCode == "authorization_pending" || errorCode == "slow_down") {
            return OpenAiDeviceAuthPollResponse(status = "pending")
        }
        return OpenAiDeviceAuthPollResponse(
            status = "failed",
            error = "Device authorization poll failed (HTTP $status).",
        )
    }
}
