package io.github.stream29.kodex.cli.app

import dev.kauri.framework.WindowDisplayMode
import dev.kauri.framework.WindowPlacement
import dev.kauri.framework.WindowPosition
import dev.kauri.framework.WindowSize
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.LocalStorageScope
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class DesktopWindowStateRepository(private val store: ClientLocalStore) {
    suspend fun load(): WindowPlacement =
        onFailure(null) { store.get(LocalStorageScope.Device, Namespace, Key)?.let(::decode) } ?: DefaultPlacement

    /** Returns false on storage failure so the caller can retry the latest placement at shutdown. */
    suspend fun save(placement: WindowPlacement): Boolean = onFailure(false) {
        val value = buildJsonObject {
            put("version", Version)
            put("width", placement.normalSize.width)
            put("height", placement.normalSize.height)
            placement.normalPosition?.let {
                put("x", it.x)
                put("y", it.y)
            }
            put("maximized", placement.mode == WindowDisplayMode.Maximized)
        }
        store.put(LocalStorageScope.Device, Namespace, Key, value.toString())
        true
    }
}

private const val Namespace = "desktop.window"
private const val Key = "main"
private const val Version = 1
private val DefaultPlacement = WindowPlacement(WindowSize(1180, 860))
private val PlacementFields = setOf("version", "width", "height", "x", "y", "maximized")
private val JsonInteger = Regex("-?(0|[1-9][0-9]*)")

private fun decode(value: String): WindowPlacement? {
    val fields = Json.parseToJsonElement(value) as? JsonObject ?: return null
    if (!PlacementFields.containsAll(fields.keys) || fields.integer("version") != Version) return null
    val width = fields.integer("width")?.takeIf { it > 0 } ?: return null
    val height = fields.integer("height")?.takeIf { it > 0 } ?: return null
    val position = if ("x" in fields || "y" in fields) {
        WindowPosition(fields.integer("x") ?: return null, fields.integer("y") ?: return null)
    } else {
        null
    }
    val mode = when (fields.literal("maximized")) {
        "true" -> WindowDisplayMode.Maximized
        "false" -> WindowDisplayMode.Normal
        else -> return null
    }
    return WindowPlacement(WindowSize(width, height), position, mode)
}

private fun JsonObject.literal(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.content

private fun JsonObject.integer(key: String): Int? =
    literal(key)?.takeIf(JsonInteger::matches)?.toIntOrNull()

private inline fun <T> onFailure(fallback: T, action: () -> T): T = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    fallback
}
