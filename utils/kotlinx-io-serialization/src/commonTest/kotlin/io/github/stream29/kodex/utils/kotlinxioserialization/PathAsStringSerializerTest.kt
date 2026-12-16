package io.github.stream29.kodex.utils.kotlinxioserialization

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalSerializationApi::class)
val pathAsStringSerializerTest by testSuite {
    test("descriptor is a non-null primitive string named for Path") {
        val descriptor = PathAsStringSerializer.descriptor
        assertEquals("kotlinx.io.files.Path", descriptor.serialName)
        assertEquals(PrimitiveKind.STRING, descriptor.kind)
        assertEquals(0, descriptor.elementsCount)
        assertFalse(descriptor.isNullable)
    }

    test("relative and platform-native absolute paths round-trip as JSON strings") {
        // Joining path segments reads Node's path module on Wasm. Serialization only needs the path text.
        val paths = listOf("directory with spaces/résumé.txt", "/tmp/résumé.txt", "C:\\Temp\\résumé.txt")
        for (text in paths) {
            val path = Path(text)
            val encoded = Json.encodeToString(PathAsStringSerializer, path)
            assertEquals(Json.encodeToString(path.toString()), encoded)
            assertEquals(path, Json.decodeFromString(PathAsStringSerializer, encoded))
        }
    }
}
