@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.impl

import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenEndpointAuthMethod
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.mcp.streamablehttp.McpStreamableHttpClient
import io.github.stream29.kodex.mcp.pkceS256CodeChallenge
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.headers
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.http.auth.parseAuthorizationHeader
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.util.generateNonceBlocking
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Shared OAuth browser-login preparation and token-refresh implementation for
 * Streamable HTTP servers.
 */
public actual class DefaultMcpOAuthClient internal constructor(
    private val httpClientFactory: () -> HttpClient,
) : McpOAuthLoginPreparer, McpOAuthTokenRefresher {
    internal constructor(httpClient: HttpClient) : this(httpClientFactory = { httpClient })

    private val httpClient: HttpClient by lazy(httpClientFactory)
    /** Discovers/registers and prepares PKCE without opening a callback listener. */
    actual override suspend fun prepare(
        configuration: McpServerConfiguration.StreamableHttp,
    ): PreparedMcpOAuthLogin {
        val configuredOAuth = configuration.oauth as? McpOAuthConfiguration.Uninitialized
            ?: throw IllegalArgumentException(
                "An MCP OAuth login requires an uninitialized configuration.",
            )
        val challenge = discoverAuthorizationChallenge(configuration)
        val secrets = configuration.diagnosticSecrets()
        val metadata = resolveMetadata(
            serverUrl = configuration.url,
            oauth = configuredOAuth,
            challenge = challenge,
            secrets = secrets,
        )
        val registeredClient = resolveClient(configuredOAuth.client, metadata, secrets)
        val oauth = configuredOAuth.copy(
            client = registeredClient.client,
            resource = metadata.resource,
            scopes = metadata.scopes,
        )
        val resolvedMetadata = metadata.copy(
            tokenEndpointAuthMethod = registeredClient.tokenEndpointAuthMethod,
        )
        val verifier = generateNonceBlocking(CodeVerifierLength)
        val state = generateNonceBlocking(StateLength)
        return PreparedMcpOAuthLogin(
            preparedConfiguration = oauth,
            state = state,
            authorizationUrl = authorizationUrl(
                endpoint = resolvedMetadata.authorizationEndpoint,
                oauth = oauth,
                verifier = verifier,
                state = state,
            ),
            exchange = { code -> exchangeMcpAuthorizationCode(httpClient, oauth, resolvedMetadata, verifier, code) },
        )
    }

    actual override suspend fun refresh(
        configuration: McpOAuthConfiguration.Initialized,
    ): McpOAuthConfiguration.Initialized {
        val refreshToken = configuration.refreshToken
            ?: throw IllegalStateException("The MCP OAuth token cannot be refreshed.")
        val secrets = configuration.client.tokenRequestSecrets(
            configuration.tokenEndpointAuthMethod,
            listOf(refreshToken.value, configuration.accessToken.value),
        )
        val tokens = httpClient.submitTokenRequest(
            phase = "MCP OAuth token refresh",
            endpoint = configuration.resolvedTokenEndpoint,
            method = configuration.tokenEndpointAuthMethod,
            clientId = requireNotNull(configuration.client.clientId) {
                "The initialized MCP OAuth client has no client id."
            },
            clientSecret = configuration.client.clientSecret,
            secrets = secrets,
        ) {
            append("grant_type", "refresh_token")
            append("refresh_token", refreshToken.value)
            configuration.resource?.let { resource -> append("resource", resource) }
            if (configuration.scopes.isNotEmpty()) {
                append("scope", configuration.scopes.joinToString(" "))
            }
        }
        val tokenType = tokens.tokenType ?: configuration.tokenType
        tokenType.requireBearerTokenType()
        return configuration.copy(
            accessToken = McpSecret(tokens.accessToken),
            refreshToken = tokens.refreshToken?.let(::McpSecret) ?: refreshToken,
            tokenType = tokenType,
            expiresAtEpochSeconds = tokens.expiresInSeconds?.let { expiresIn ->
                (Clock.System.now() + expiresIn.seconds).epochSeconds
            },
        )
    }

    private suspend fun discoverAuthorizationChallenge(
        configuration: McpServerConfiguration.StreamableHttp,
    ): OAuthChallenge? {
        val phase = "MCP OAuth authorization challenge at ${configuration.url}"
        val secrets = configuration.diagnosticSecrets()
        return oauthRequest(phase, secrets) {
            httpClient.preparePost(configuration.url) {
                headers {
                    configuration.headers.forEach { (name, value) -> set(name, value.value) }
                }
                header(
                    HttpHeaders.Accept,
                    "${ContentType.Application.Json}, ${ContentType.Text.EventStream}",
                )
                contentType(ContentType.Application.Json)
                setBody(OAuthChallengeRequest)
            }.execute { response ->
                when {
                    response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden ->
                        response.oauthChallenge(phase, secrets)
                    response.status.isSuccess() || response.status == HttpStatusCode.NotFound ||
                        response.status == HttpStatusCode.MethodNotAllowed -> null
                    else -> throw response.oauthResponseFailure(phase, secrets)
                }
            }
        }
    }

    private suspend fun resolveMetadata(
        serverUrl: String,
        oauth: McpOAuthConfiguration.Uninitialized,
        challenge: OAuthChallenge?,
        secrets: List<String>,
    ): ResolvedOAuthMetadata {
        val explicitAuthorization = oauth.client.authorizationEndpoint
        val explicitToken = oauth.client.tokenEndpoint
        val resourceMetadata = discoverResourceMetadata(
            serverUrl = serverUrl,
            advertisedUrl = challenge?.resourceMetadataUrl,
            secrets = secrets,
        )
        val resourceMetadataDocument = resourceMetadata?.document
        val discoveredResource = resourceMetadata?.resource
        discoveredResource?.requireMatchingResource(serverUrl)
        oauth.resource?.requireMatchingResource(serverUrl)
        val resource = oauth.resource ?: discoveredResource ?: serverUrl.canonicalResource()
        val authorizationServer = resourceMetadataDocument
            ?.get("authorization_servers")
            ?.jsonArray
            ?.firstOrNull()
            ?.jsonPrimitive
            ?.content
        val requiresAuthorizationMetadata =
            explicitAuthorization == null ||
                explicitToken == null ||
                oauth.client.clientId == null
        val authorizationMetadata = authorizationServer
            ?.let { server -> discoverAuthorizationMetadata(server, secrets) }
            ?: if (requiresAuthorizationMetadata) {
                discoverAuthorizationMetadata(serverUrl.origin(), secrets, required = true)
            } else {
                null
            }
        val authorizationEndpoint = explicitAuthorization
            ?: authorizationMetadata?.requiredString("authorization_endpoint")
            ?: throw IllegalStateException(
                "MCP OAuth metadata is missing 'authorization_endpoint'.",
            )
        val tokenEndpoint = explicitToken
            ?: authorizationMetadata?.requiredString("token_endpoint")
            ?: throw IllegalStateException("MCP OAuth metadata is missing 'token_endpoint'.")
        if (authorizationMetadata != null) {
            val codeChallengeMethods = authorizationMetadata
                .get("code_challenge_methods_supported")
                ?.jsonArray
                ?.map { element -> element.jsonPrimitive.content }
                .orEmpty()
            require("S256" in codeChallengeMethods) {
                "The MCP OAuth authorization server does not advertise PKCE S256 support."
            }
        }
        val methods = when (authorizationMetadata) {
            null -> emptyList()
            else -> authorizationMetadata
                .get("token_endpoint_auth_methods_supported")
                ?.jsonArray
                ?.map { element -> element.jsonPrimitive.content }
                ?: listOf("client_secret_basic")
        }
        val scopes = oauth.scopes.ifEmpty {
            challenge?.scopes
                ?.takeIf(List<String>::isNotEmpty)
                ?: resourceMetadataDocument
                    ?.get("scopes_supported")
                    ?.jsonArray
                    ?.map { element -> element.jsonPrimitive.content }
                    .orEmpty()
        }
        return ResolvedOAuthMetadata(
            authorizationEndpoint = authorizationEndpoint,
            tokenEndpoint = tokenEndpoint,
            tokenEndpointAuthMethods = methods,
            registrationEndpoint = authorizationMetadata
                ?.get("registration_endpoint")
                ?.jsonPrimitive
                ?.content
                ?.takeIf(String::isNotBlank),
            resource = resource,
            scopes = scopes,
        )
    }

    private suspend fun discoverResourceMetadata(
        serverUrl: String,
        advertisedUrl: String?,
        secrets: List<String>,
    ): ProtectedResourceMetadata? {
        if (advertisedUrl != null) {
            val document = getMetadata(advertisedUrl, "protected-resource", secrets, optional = false)
                ?: error("Required protected-resource metadata is absent.")
            return document.toProtectedResourceMetadata(serverUrl.canonicalResource())
        }
        val url = Url(serverUrl)
        val origin = serverUrl.origin()
        val path = url.encodedPath.takeUnless { it == "/" }.orEmpty()
        val query = url.encodedQuery
            .takeIf(String::isNotEmpty)
            ?.let { encoded -> "?$encoded" }
            .orEmpty()
        val candidates = listOf(
            "$origin/.well-known/oauth-protected-resource$path$query" to
                serverUrl.canonicalResource(),
            "$origin/.well-known/oauth-protected-resource" to origin,
        ).distinct()
        return tryMetadataCandidates(candidates) { (candidate, expectedResource) ->
            getMetadata(candidate, "protected-resource", secrets, optional = true)
                ?.toProtectedResourceMetadata(expectedResource)
        }
    }

    private suspend fun discoverAuthorizationMetadata(
        server: String,
        secrets: List<String>,
        required: Boolean = false,
    ): JsonObject? {
        val normalized = server.trimEnd('/')
        val url = Url(normalized)
        val origin = normalized.origin()
        val path = url.encodedPath.takeUnless { it == "/" }.orEmpty()
        val candidates = listOf(
            "$origin/.well-known/oauth-authorization-server$path",
            "$origin/.well-known/openid-configuration$path",
            "$normalized/.well-known/openid-configuration",
        ).distinct()
        return tryMetadataCandidates(candidates) { candidate ->
            getMetadata(candidate, "authorization-server", secrets, optional = !required)?.also { metadata ->
                metadata.requiredString("issuer").requireSameOAuthIssuer(normalized)
            }
        }
    }

    private suspend fun getMetadata(url: String, kind: String, secrets: List<String>, optional: Boolean): JsonObject? {
        val phase = "MCP OAuth $kind discovery at $url"
        return oauthRequest(phase, secrets) {
            httpClient.prepareGet(url).execute { response ->
                if (optional && (response.status == HttpStatusCode.NotFound || response.status == HttpStatusCode.Gone)) null
                else response.requireOAuthDocument(phase, secrets)
            }
        }
    }

    private suspend fun resolveClient(
        client: McpOAuthClient,
        metadata: ResolvedOAuthMetadata,
        secrets: List<String>,
    ): RegisteredOAuthClient {
        if (client.clientId != null) {
            return RegisteredOAuthClient(
                client = client,
                tokenEndpointAuthMethod = selectTokenAuthMethod(
                    advertised = metadata.tokenEndpointAuthMethods,
                    hasClientSecret = client.clientSecret != null,
                ),
            )
        }
        val registrationEndpoint = metadata.registrationEndpoint
            ?: throw IllegalStateException(
                "The MCP OAuth server requires a pre-registered client id.",
            )
        val requestedMethod = selectRegistrationTokenAuthMethod(
            metadata.tokenEndpointAuthMethods,
        )
        val body = buildJsonObject {
            put("client_name", "Kodex")
            put("redirect_uris", buildJsonArray { add(JsonPrimitive(client.redirectUri)) })
            put("token_endpoint_auth_method", requestedMethod.serializedName)
        }
        val phase = "MCP OAuth client registration at $registrationEndpoint"
        val registered = oauthRequest(phase, secrets) {
            httpClient.preparePost(registrationEndpoint) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }.execute { response -> response.requireOAuthDocument(phase, secrets) }
        }
        val registeredClientId = registered.requiredString("client_id")
        val registeredSecret = registered["client_secret"]
            ?.jsonPrimitive
            ?.content
            ?.let(::McpSecret)
        val registeredMethod = registered["token_endpoint_auth_method"]
            ?.jsonPrimitive
            ?.content
            ?.let(::tokenEndpointAuthMethod)
            ?: requestedMethod
        require(
            metadata.tokenEndpointAuthMethods.isEmpty() ||
                registeredMethod.serializedName in metadata.tokenEndpointAuthMethods,
        ) {
            "The MCP OAuth registration returned an unadvertised client authentication method."
        }
        require(
            registeredMethod == McpOAuthTokenEndpointAuthMethod.None ||
                registeredSecret != null,
        ) {
            "The MCP OAuth registration omitted its required client secret."
        }
        return RegisteredOAuthClient(
            client = client.copy(
                clientId = registeredClientId,
                clientSecret = registeredSecret,
            ),
            tokenEndpointAuthMethod = registeredMethod,
        )
    }
}

/** Creates one OAuth client whose HTTP lifetime follows this scope, lazily on first use. */
public actual fun CoroutineScope.DefaultMcpOAuthClient(): DefaultMcpOAuthClient =
    DefaultMcpOAuthClient(
        httpClientFactory = { McpStreamableHttpClient() },
    )

/** Backend-private PKCE material remains in the exchange closure, never in RPC models. */
public actual class PreparedMcpOAuthLogin actual constructor(
    public actual val preparedConfiguration: McpOAuthConfiguration.Uninitialized,
    public actual val state: String,
    public actual val authorizationUrl: String,
    private val exchange: suspend (String) -> McpOAuthConfiguration.Initialized,
) {
    public actual suspend fun exchangeCode(code: String): McpOAuthConfiguration.Initialized = exchange(code)
}

private suspend fun exchangeMcpAuthorizationCode(
    httpClient: HttpClient,
    oauth: McpOAuthConfiguration.Uninitialized,
    metadata: ResolvedOAuthMetadata,
    verifier: String,
    code: String,
): McpOAuthConfiguration.Initialized {
    val phase = "MCP OAuth authorization code exchange"
    val secrets = oauth.client.tokenRequestSecrets(metadata.tokenEndpointAuthMethod, listOf(code, verifier))
    val tokens = httpClient.submitTokenRequest(
        phase = phase,
        endpoint = metadata.tokenEndpoint,
        method = metadata.tokenEndpointAuthMethod,
        clientId = requireNotNull(oauth.client.clientId) {
            "The prepared MCP OAuth client has no client id."
        },
        clientSecret = oauth.client.clientSecret,
        secrets = secrets,
    ) {
        append("grant_type", "authorization_code")
        append("code", code)
        append("redirect_uri", oauth.client.redirectUri)
        append("code_verifier", verifier)
        append("resource", requireNotNull(oauth.resource))
    }
    val tokenType = tokens.tokenType ?: "Bearer"
    tokenType.requireBearerTokenType()
    return McpOAuthConfiguration.Initialized(
        client = oauth.client,
        resource = oauth.resource,
        scopes = oauth.scopes,
        resolvedAuthorizationEndpoint = metadata.authorizationEndpoint,
        resolvedTokenEndpoint = metadata.tokenEndpoint,
        tokenEndpointAuthMethod = metadata.tokenEndpointAuthMethod,
        accessToken = McpSecret(tokens.accessToken),
        refreshToken = tokens.refreshToken?.let(::McpSecret),
        tokenType = tokenType,
        expiresAtEpochSeconds = tokens.expiresInSeconds?.let { expiresIn ->
            (Clock.System.now() + expiresIn.seconds).epochSeconds
        },
    )
}

private data class ResolvedOAuthMetadata(
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val tokenEndpointAuthMethods: List<String>,
    val registrationEndpoint: String?,
    val resource: String,
    val scopes: List<String>,
    val tokenEndpointAuthMethod: McpOAuthTokenEndpointAuthMethod =
        McpOAuthTokenEndpointAuthMethod.None,
)

private data class ProtectedResourceMetadata(
    val document: JsonObject,
    val resource: String,
)

private data class RegisteredOAuthClient(
    val client: McpOAuthClient,
    val tokenEndpointAuthMethod: McpOAuthTokenEndpointAuthMethod,
)

private data class OAuthChallenge(
    val resourceMetadataUrl: String?,
    val scopes: List<String>,
)

private data class OAuthTokenResponse(
    val accessToken: String,
    val refreshToken: String?,
    val tokenType: String?,
    val expiresInSeconds: Long?,
)

private fun authorizationUrl(
    endpoint: String,
    oauth: McpOAuthConfiguration.Uninitialized,
    verifier: String,
    state: String,
): String =
    URLBuilder(endpoint).apply {
        parameters.append("response_type", "code")
        parameters.append(
            "client_id",
            requireNotNull(oauth.client.clientId) {
                "The prepared MCP OAuth client has no client id."
            },
        )
        parameters.append("redirect_uri", oauth.client.redirectUri)
        parameters.append("code_challenge", pkceS256CodeChallenge(verifier))
        parameters.append("code_challenge_method", "S256")
        parameters.append("state", state)
        if (oauth.scopes.isNotEmpty()) {
            parameters.append("scope", oauth.scopes.joinToString(" "))
        }
        parameters.append("resource", requireNotNull(oauth.resource))
    }.buildString()

private suspend fun HttpClient.submitTokenRequest(
    phase: String,
    endpoint: String,
    method: McpOAuthTokenEndpointAuthMethod,
    clientId: String,
    clientSecret: McpSecret?,
    secrets: List<String>,
    parameters: ParametersBuilder.() -> Unit,
): OAuthTokenResponse {
    val values = Parameters.build {
        parameters()
        when (method) {
            McpOAuthTokenEndpointAuthMethod.ClientSecretBasic -> Unit
            McpOAuthTokenEndpointAuthMethod.ClientSecretPost -> {
                append("client_id", clientId)
                clientSecret?.let { secret -> append("client_secret", secret.value) }
            }

            McpOAuthTokenEndpointAuthMethod.None -> append("client_id", clientId)
        }
    }
    val authorization = if (method == McpOAuthTokenEndpointAuthMethod.ClientSecretBasic) {
        basicAuthorization(clientId, clientSecret?.value.orEmpty())
    } else null
    return oauthRequest("$phase at $endpoint", secrets) {
        preparePost(endpoint) {
            setBody(FormDataContent(values))
            authorization?.let { header(HttpHeaders.Authorization, it) }
        }.execute { response -> response.requireTokenResponse("$phase at $endpoint", secrets) }
    }
}

private fun McpOAuthClient.tokenRequestSecrets(
    method: McpOAuthTokenEndpointAuthMethod,
    parameters: List<String>,
): List<String> {
    val basic = if (method == McpOAuthTokenEndpointAuthMethod.ClientSecretBasic && clientId != null) {
        basicAuthorization(checkNotNull(clientId), clientSecret?.value.orEmpty()).substringAfter(' ')
    } else null
    return (parameters + listOfNotNull(clientSecret?.value, basic)).withUrlEncodings()
}

private suspend fun HttpResponse.requireTokenResponse(phase: String, secrets: List<String>): OAuthTokenResponse {
    val body = requireOAuthDocument(phase, secrets)
    val access = body.stringOrNull("access_token") ?: throw McpDiagnosticException(
        redactMcpDiagnostic("$phase (HTTP ${status.value}): missing or invalid 'access_token'.", secrets),
    )
    return OAuthTokenResponse(
        accessToken = access,
        refreshToken = body.stringOrNull("refresh_token"),
        tokenType = body.stringOrNull("token_type"),
        expiresInSeconds = (body["expires_in"] as? JsonPrimitive)?.longOrNull,
    )
}

private suspend inline fun <T> oauthRequest(phase: String, secrets: List<String>, block: () -> T): T =
    try {
        block()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (diagnostic: McpDiagnosticException) {
        throw diagnostic
    } catch (failure: Exception) {
        throw failure.asMcpDiagnosticException(redactMcpDiagnostic(phase, secrets), secrets)
    }

private suspend inline fun <Candidate, Value : Any> tryMetadataCandidates(
    candidates: List<Candidate>,
    read: (Candidate) -> Value?,
): Value? {
    val failures = mutableListOf<McpDiagnosticException>()
    for (candidate in candidates) {
        try {
            read(candidate)?.let { return it }
        } catch (failure: McpDiagnosticException) {
            failures += failure
        }
    }
    failures.firstOrNull()?.let { first ->
        failures.drop(1).forEach(first::addSuppressed)
        throw first
    }
    return null
}

private suspend fun HttpResponse.requireOAuthDocument(phase: String, secrets: List<String>): JsonObject {
    val context = redactMcpDiagnostic("$phase (HTTP ${status.value})", secrets)
    val bytes = oauthRequest(context, secrets) {
        val channel = bodyAsChannel()
        try {
            val buffer = channel.readBuffer(MaxOAuthResponseBytes + 1L)
            if (buffer.size <= MaxOAuthResponseBytes) channel.closedCause?.let { throw it }
            buffer.readByteArray()
        } finally {
            channel.cancel(CancellationException("Finished reading MCP OAuth diagnostics response."))
        }
    }
    if (bytes.size > MaxOAuthResponseBytes) {
        throw McpDiagnosticException("$context: response exceeded $MaxOAuthResponseBytes bytes.")
    }
    val document = try {
        OAuthJson.parseToJsonElement(bytes.decodeToString()) as? JsonObject
            ?: throw McpDiagnosticException("$context: expected a JSON object.")
    } catch (failure: kotlinx.serialization.SerializationException) {
        // Serialization exceptions can quote the input, including credentials from a 2xx body.
        val position = OAuthJsonOffset.find(failure.message.orEmpty())?.value
        throw McpDiagnosticException(
            "$context: ${failure::class.simpleName}: malformed JSON${position?.let { " ($it)" }.orEmpty()}.",
        )
    }
    if (!status.isSuccess() || "error" in document) throw oauthResponseFailure(context, document, secrets)
    return document
}

private suspend fun HttpResponse.oauthResponseFailure(phase: String, secrets: List<String>): McpDiagnosticException =
    try {
        requireOAuthDocument(phase, secrets)
        error("An OAuth failure response unexpectedly succeeded.")
    } catch (failure: McpDiagnosticException) {
        failure
    }

private fun oauthResponseFailure(phase: String, document: JsonObject, secrets: List<String>): McpDiagnosticException {
    val responseSecrets = OAuthResponseSecretFields.mapNotNull(document::stringOrNull).withUrlEncodings()
    val diagnostic = listOf("error", "error_description").mapNotNull { field ->
        document.stringOrNull(field)?.let { "$field=$it" }
    }.joinToString("; ").ifEmpty { "OAuth response contained no error description." }
    return McpDiagnosticException(redactMcpDiagnostic("$phase: $diagnostic", secrets + responseSecrets))
}

private fun JsonObject.stringOrNull(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

private fun JsonObject.requiredString(name: String): String =
    stringOrNull(name)
        ?: throw IllegalStateException("MCP OAuth metadata is missing or has an invalid '$name'.")

private fun HttpResponse.oauthChallenge(phase: String, secrets: List<String>): OAuthChallenge? =
    headers
        .getAll(HttpHeaders.WWWAuthenticate)
        .orEmpty()
        .flatMap(String::splitAuthorizationChallenges)
        .firstNotNullOfOrNull { value ->
            val parsed = try {
                parseAuthorizationHeader(value) as? HttpAuthHeader.Parameterized
            } catch (failure: Exception) {
                if (!value.substringBefore(' ').equals("Bearer", ignoreCase = true)) return@firstNotNullOfOrNull null
                val context = redactMcpDiagnostic("$phase (HTTP ${status.value})", secrets)
                // Header parsing failures may quote the raw challenge and its credentials.
                throw McpDiagnosticException("$context: ${failure::class.simpleName}: malformed Bearer challenge.")
            }
            parsed
                ?.takeIf { header -> header.authScheme.equals("Bearer", ignoreCase = true) }
                ?.parameters
                ?.associate { parameter -> parameter.name.lowercase() to parameter.value }
                ?.let { parameters ->
                    OAuthChallenge(
                        resourceMetadataUrl = parameters["resource_metadata"],
                        scopes = parameters["scope"]
                            ?.split(Whitespace)
                            ?.filter(String::isNotEmpty)
                            .orEmpty(),
                    )
                }
        }

private fun String.splitAuthorizationChallenges(): List<String> {
    val challenges = mutableListOf<String>()
    var start = 0
    var quoted = false
    var escaped = false
    forEachIndexed { index, character ->
        when {
            escaped -> escaped = false
            quoted && character == '\\' -> escaped = true
            character == '"' -> quoted = !quoted
            character == ',' && !quoted -> {
                val next = skipWhitespace(index + 1)
                val tokenEnd = skipToken(next)
                val afterToken = skipWhitespace(tokenEnd)
                val beginsChallenge =
                    tokenEnd > next && getOrNull(afterToken) != '='
                if (beginsChallenge) {
                    substring(start, index).trim()
                        .takeIf(String::isNotEmpty)
                        ?.let(challenges::add)
                    start = next
                }
            }
        }
    }
    substring(start).trim()
        .takeIf(String::isNotEmpty)
        ?.let(challenges::add)
    return challenges
}

private fun String.skipWhitespace(startIndex: Int): Int {
    var index = startIndex
    while (getOrNull(index)?.isWhitespace() == true) index += 1
    return index
}

private fun String.skipToken(startIndex: Int): Int {
    var index = startIndex
    while (getOrNull(index)?.isAuthorizationTokenCharacter() == true) index += 1
    return index
}

private fun Char.isAuthorizationTokenCharacter(): Boolean =
    isLetterOrDigit() || this in AuthorizationTokenPunctuation

private fun selectTokenAuthMethod(
    advertised: List<String>,
    hasClientSecret: Boolean,
): McpOAuthTokenEndpointAuthMethod {
    val candidates = advertised.ifEmpty {
        if (hasClientSecret) listOf("client_secret_post") else listOf("none")
    }
    return when {
        hasClientSecret && "client_secret_basic" in candidates ->
            McpOAuthTokenEndpointAuthMethod.ClientSecretBasic

        hasClientSecret && "client_secret_post" in candidates ->
            McpOAuthTokenEndpointAuthMethod.ClientSecretPost

        "none" in candidates -> McpOAuthTokenEndpointAuthMethod.None
        else -> throw IllegalStateException(
            "The MCP OAuth token endpoint has no supported client authentication method.",
        )
    }
}

private fun selectRegistrationTokenAuthMethod(
    advertised: List<String>,
): McpOAuthTokenEndpointAuthMethod {
    val candidates = advertised.ifEmpty { listOf("none") }
    return when {
        "none" in candidates -> McpOAuthTokenEndpointAuthMethod.None
        "client_secret_basic" in candidates ->
            McpOAuthTokenEndpointAuthMethod.ClientSecretBasic

        "client_secret_post" in candidates ->
            McpOAuthTokenEndpointAuthMethod.ClientSecretPost

        else -> throw IllegalStateException(
            "The MCP OAuth server has no supported dynamic client authentication method.",
        )
    }
}

private fun tokenEndpointAuthMethod(value: String): McpOAuthTokenEndpointAuthMethod =
    when (value) {
        "client_secret_basic" -> McpOAuthTokenEndpointAuthMethod.ClientSecretBasic
        "client_secret_post" -> McpOAuthTokenEndpointAuthMethod.ClientSecretPost
        "none" -> McpOAuthTokenEndpointAuthMethod.None
        else -> throw IllegalStateException(
            "The MCP OAuth registration returned an unsupported client authentication method.",
        )
    }

private val McpOAuthTokenEndpointAuthMethod.serializedName: String
    get() = when (this) {
        McpOAuthTokenEndpointAuthMethod.ClientSecretBasic -> "client_secret_basic"
        McpOAuthTokenEndpointAuthMethod.ClientSecretPost -> "client_secret_post"
        McpOAuthTokenEndpointAuthMethod.None -> "none"
    }

private fun String.requireBearerTokenType() {
    require(equals("Bearer", ignoreCase = true)) {
        "The MCP OAuth token endpoint returned an unsupported token type."
    }
}

private fun String.requireMatchingResource(serverUrl: String) {
    val resource = Url(this)
    val server = Url(serverUrl)
    val resourcePath = resource.encodedPath.trimEnd('/')
    val serverPath = server.encodedPath.trimEnd('/')
    require(
        resource.protocol.name.equals(server.protocol.name, ignoreCase = true) &&
            resource.host.equals(server.host, ignoreCase = true) &&
            resource.port == server.port &&
            resource.fragment.isEmpty() &&
            (serverPath == resourcePath || serverPath.startsWith("$resourcePath/")),
    ) {
        "The MCP OAuth protected resource does not match the configured server."
    }
}

private fun JsonObject.toProtectedResourceMetadata(
    expectedResource: String,
): ProtectedResourceMetadata {
    val resource = requiredString("resource")
    require(resource.canonicalResource() == expectedResource.canonicalResource()) {
        "The MCP OAuth protected-resource metadata does not match its resource."
    }
    return ProtectedResourceMetadata(document = this, resource = resource)
}

private fun String.requireSameOAuthIssuer(expectedIssuer: String) {
    require(canonicalResource() == expectedIssuer.canonicalResource()) {
        "The MCP OAuth authorization-server metadata has an unexpected issuer."
    }
}

private fun String.canonicalResource(): String {
    val url = Url(this)
    require(url.fragment.isEmpty()) {
        "An MCP OAuth resource identifier must not contain a fragment."
    }
    val path = url.encodedPath.trimEnd('/').takeUnless { it == "/" }.orEmpty()
    val query = url.encodedQuery
        .takeIf(String::isNotEmpty)
        ?.let { encoded -> "?$encoded" }
        .orEmpty()
    return "${origin()}$path$query"
}

private fun String.origin(): String {
    val url = Url(this)
    val defaultPort = url.protocol.defaultPort
    val port = if (url.port == defaultPort) "" else ":${url.port}"
    val host = if (':' in url.host && !url.host.startsWith('[')) {
        "[${url.host}]"
    } else {
        url.host
    }
    return "${url.protocol.name}://$host$port"
}

private fun basicAuthorization(clientId: String, clientSecret: String): String {
    val encodedClientId = clientId.encodeURLParameter(spaceToPlus = true)
    val encodedClientSecret = clientSecret.encodeURLParameter(spaceToPlus = true)
    return "Basic ${Base64.encode("$encodedClientId:$encodedClientSecret".encodeToByteArray())}"
}

private val OAuthJson = Json { ignoreUnknownKeys = true }
private const val MaxOAuthResponseBytes = 64 * 1024
private val OAuthJsonOffset = Regex("""\boffset \d+""")
private val OAuthResponseSecretFields = listOf(
    "access_token", "refresh_token", "id_token", "client_secret", "registration_access_token", "code", "code_verifier",
)

private val Whitespace = Regex("\\s+")
private const val AuthorizationTokenPunctuation: String = "!#$%&'*+-.^_`|~"
private val OAuthChallengeRequest: String =
    """
    {
      "jsonrpc": "2.0",
      "id": "kodex-oauth-discovery",
      "method": "initialize",
      "params": {
        "protocolVersion": "2025-11-25",
        "capabilities": {},
        "clientInfo": {"name": "Kodex", "version": "oauth-discovery"}
      }
    }
    """.trimIndent()
private const val StateLength: Int = 64
private const val CodeVerifierLength: Int = 96
