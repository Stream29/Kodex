package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.LocalStorageCapacityException
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import io.github.stream29.kodex.utils.localstorage.LocalStorageValidationException
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DesktopLocalStatePath = "/api/v1/local-state"

internal fun isDesktopLocalStatePath(path: String): Boolean =
    path == DesktopLocalStatePath || path.startsWith("$DesktopLocalStatePath/")

private val localAddress = Regex("$DesktopLocalStatePath/(device|backend)/([a-z][a-z0-9._-]{0,63})(?:/([a-zA-Z0-9._:-]{1,128}))?")
// A 64 KiB string can expand sixfold in JSON when every byte is an escaped control character.
private const val MaxValueBodyBytes = 6 * 65_536L + 64

internal suspend fun ApplicationCall.serveDesktopLocalState(store: ClientLocalStore, normalizedBackendUrl: String) {
    val address = localAddress.matchEntire(request.uri)
        ?: return respond(HttpStatusCode.BadRequest)
    val (scopeKind, namespace, key) = address.destructured
    if (namespace.startsWith("desktop.")) return respond(HttpStatusCode.Forbidden)
    if (key == "." || key == "..") return respond(HttpStatusCode.BadRequest)
    val scope = if (scopeKind == "device") LocalStorageScope.Device
        else LocalStorageScope.Backend(desktopAssetSha256(normalizedBackendUrl.encodeToByteArray()))
    try {
        when (request.local.method) {
            HttpMethod.Get -> {
                if (key.isNotEmpty()) return respond(HttpStatusCode.MethodNotAllowed)
                val entries = store.getNamespace(scope, namespace)
                val result = buildJsonObject { put("entries", JsonObject(entries.mapValues { JsonPrimitive(it.value) })) }
                respondText(result.toString(), ContentType.Application.Json)
            }
            HttpMethod.Put -> {
                if (key.isEmpty()) return respond(HttpStatusCode.MethodNotAllowed)
                if (request.contentType().withoutParameters() != ContentType.Application.Json) {
                    return respond(HttpStatusCode.UnsupportedMediaType)
                }
                val bytes = receiveChannel().readBuffer(MaxValueBodyBytes + 1).readByteArray()
                if (bytes.size > MaxValueBodyBytes) return respond(HttpStatusCode.PayloadTooLarge)
                val value = runCatching {
                    val root = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                    (root?.get("value") as? JsonPrimitive)?.takeIf { it.isString && root.size == 1 }?.content
                }.getOrNull() ?: return respond(HttpStatusCode.BadRequest)
                store.put(scope, namespace, key, value)
                respond(HttpStatusCode.NoContent)
            }
            HttpMethod.Delete -> {
                if (key.isEmpty()) return respond(HttpStatusCode.MethodNotAllowed)
                store.delete(scope, namespace, key)
                respond(HttpStatusCode.NoContent)
            }
            else -> respond(HttpStatusCode.MethodNotAllowed)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: LocalStorageValidationException) {
        respond(HttpStatusCode.BadRequest)
    } catch (_: LocalStorageCapacityException) {
        respond(HttpStatusCode.Conflict)
    } catch (_: Exception) {
        respond(HttpStatusCode.ServiceUnavailable)
    }
}
