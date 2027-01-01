package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.PostgresWebPushSubscriptionStore
import io.github.stream29.kodex.app.backend.persistence.PushBinding
import io.github.stream29.kodex.app.backend.persistence.PushSubscription
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.originsMatch
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.rpc.contract.http.WebPushScopeHeader
import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushSubscriptionPath
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.net.URI
import java.security.MessageDigest

internal fun Routing.installCloudWebPushRoutes(
    authentication: CloudBusinessAuthentication,
    config: CloudBackendServerConfig,
    trustedProxies: TrustedProxyAllowlist,
    store: PostgresWebPushSubscriptionStore,
    push: CloudWebPushConfig?,
) {
    suspend fun RoutingCall.subscription(write: Boolean) {
        try {
            val identity = authentication.authenticate(this)
            val key = identity.credential?.key as? BusinessCredentialKey.Browser
            if (identity.caller != BusinessCaller.OperatorCookie || key == null) return respond(HttpStatusCode.Forbidden)
            val scope = request.headers.getAll(WebPushScopeHeader)?.singleOrNull()
                ?: return respond(HttpStatusCode.BadRequest)
            val expected = resolveEffectiveOrigin(this, config, trustedProxies)
            val uri = URI.create(scope)
            require(scope.length <= 1024 && uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null)
            require(originsMatch("${uri.scheme}://${uri.rawAuthority}", expected.origin))
            require(uri.rawPath.matches(Regex("/(?:[a-zA-Z0-9._~-]+/)*")) && uri.normalize() == uri)
            if (!config.publicBaseUrl.isNullOrBlank()) {
                require(uri.rawPath == URI.create(expected.effectivePublicBaseUrl).rawPath.trimEnd('/') + "/")
            }
            val subscription = if (write) {
                val update = Json.decodeFromString<WebPushUpdate>(receiveText())
                val material = update.registration?.let {
                    if (push == null || it.publicKey != push.publicKey) return respond(HttpStatusCode.Conflict)
                    verifiedPushMaterial(it.endpoint, it.p256dh, it.auth)
                }
                val binding = PushBinding(update.bindingId, update.expectedVersion.toLong())
                store.change(identity.user, key.sessionHash, scope, binding, material) ?: return respond(HttpStatusCode.Conflict)
            } else {
                val root = request.queryParameters.getAll("root")?.single()?.toInt()?.also { require(it >= 0) }
                store.current(identity.user, key.sessionHash, scope, root) ?: return respond(HttpStatusCode.NotFound)
            }
            respondText(Json.encodeToString(subscription.status(push)), ContentType.Application.Json)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StorageHandoff) {
            respond(HttpStatusCode.UpgradeRequired)
        } catch (failure: BusinessRejected) {
            respond(HttpStatusCode.fromValue(failure.code.status))
        } catch (_: IllegalArgumentException) {
            respond(HttpStatusCode.BadRequest)
        } catch (_: Exception) {
            // Never send or log parsing, provider, or JDBC errors containing subscription material.
            respond(HttpStatusCode.ServiceUnavailable)
        }
    }

    route(WebPushSubscriptionPath) {
        install(NoStoreHeadersPlugin)
        install(RequestBodyLimit) { bodyLimit { 8192L } }
        get { call.subscription(write = false) }
        put { call.subscription(write = true) }
    }
}

private fun PushSubscription.status(config: CloudWebPushConfig?): WebPushStatus {
    val fingerprint = material?.let {
        val canonical = "${it.endpoint}\n${it.p256dh}\n${it.authSecret}"
        MessageDigest.getInstance("SHA-256").digest(canonical.encodeToByteArray()).pushBase64()
    }
    return WebPushStatus(binding.id, binding.version.toString(), material != null, config?.publicKey, fingerprint)
}
