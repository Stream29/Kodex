package io.github.stream29.kodex.utils.kotlinxioserialization

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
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
        for (path in listOf(Path("directory with spaces", "résumé.txt"), Path(SystemTemporaryDirectory, "résumé.txt"))) {
            val encoded = Json.encodeToString(PathAsStringSerializer, path)
            assertEquals(Json.encodeToString(path.toString()), encoded)
            assertEquals(path, Json.decodeFromString(PathAsStringSerializer, encoded))
        }
    }
}
