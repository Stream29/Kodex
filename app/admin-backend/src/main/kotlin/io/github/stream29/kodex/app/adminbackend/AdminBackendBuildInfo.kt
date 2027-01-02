package io.github.stream29.kodex.app.adminbackend

import io.github.stream29.kodex.app.backend.persistence.schema.verifyGeneratedArtifactVersionResourceBytes
import java.net.URL

private const val LineFeedByte: Byte = 0x0A
private const val CarriageReturnByte: Byte = 0x0D
private const val Utf8BomFirstByte: Int = 0xEF
private const val Utf8BomSecondByte: Int = 0xBB
private const val Utf8BomThirdByte: Int = 0xBF
private const val MinPrintableAsciiNonWhitespace: Int = 0x21
private const val MaxPrintableAsciiNonWhitespace: Int = 0x7E
private const val MaxVersionResourceBytes: Int = 256

internal class VerifiedAdminVersionResource(
    val resourceName: String,
    val value: String,
    private val rawBytes: ByteArray,
) {
    fun rawBytesCopy(): ByteArray = rawBytes.copyOf()

    fun matchesExactExpectedValue(expectedValue: String): Boolean =
        rawBytes.contentEquals("$expectedValue\n".encodeToByteArray())
}

internal class VerifiedAdminArtifactVersionResources(
    val application: VerifiedAdminVersionResource,
    val postgresSchema: VerifiedAdminVersionResource,
)

internal object AdminBackendBuildInfo {
    const val ApplicationVersionResourceName: String = "kodex-admin-version.txt"
    const val PostgresVersionResourceName: String = "kodex-postgres-version.txt"

    val version: String by lazy {
        readUniqueLfVersionResource(
            classLoader = AdminBackendBuildInfo::class.java.classLoader,
            resourceName = ApplicationVersionResourceName,
        ).value
    }

    fun decodeExactLfVersionBytes(
        resourceName: String,
        rawBytes: ByteArray,
    ): String {
        check(rawBytes.size >= 2) {
            "Artifact version resource '$resourceName' must contain a non-empty ASCII version followed by a single LF (0x0A); got ${rawBytes.size} byte(s)."
        }
        if (
            rawBytes.size >= 3 &&
            (rawBytes[0].toInt() and 0xFF) == Utf8BomFirstByte &&
            (rawBytes[1].toInt() and 0xFF) == Utf8BomSecondByte &&
            (rawBytes[2].toInt() and 0xFF) == Utf8BomThirdByte
        ) {
            throw IllegalStateException(
                "Artifact version resource '$resourceName' must not start with a UTF-8 BOM.",
            )
        }
        check(rawBytes[rawBytes.lastIndex] == LineFeedByte) {
            "Artifact version resource '$resourceName' must end with a single LF (0x0A)."
        }
        val payloadLength = rawBytes.size - 1
        for (index in 0 until payloadLength) {
            val rawByte = rawBytes[index]
            if (rawByte == CarriageReturnByte) {
                throw IllegalStateException(
                    "Artifact version resource '$resourceName' must use LF only and must not contain CR (0x0D) at byte offset $index.",
                )
            }
            if (rawByte == LineFeedByte) {
                throw IllegalStateException(
                    "Artifact version resource '$resourceName' must contain exactly one trailing LF (0x0A); found extra LF at byte offset $index.",
                )
            }
            val unsigned = rawByte.toInt() and 0xFF
            check(unsigned in MinPrintableAsciiNonWhitespace..MaxPrintableAsciiNonWhitespace) {
                "Artifact version resource '$resourceName' contains forbidden byte 0x${unsigned.toString(16).padStart(2, '0')} at offset $index; expected exact ASCII version + LF without whitespace, control bytes, or non-ASCII bytes."
            }
        }
        return rawBytes.decodeToString(
            startIndex = 0,
            endIndex = payloadLength,
            throwOnInvalidSequence = true,
        )
    }

    fun readAndVerifyVersionResources(
        classLoader: ClassLoader? = AdminBackendBuildInfo::class.java.classLoader,
    ): VerifiedAdminArtifactVersionResources = VerifiedAdminArtifactVersionResources(
        application = readUniqueLfVersionResource(
            classLoader = classLoader,
            resourceName = ApplicationVersionResourceName,
        ),
        postgresSchema = readUniqueLfVersionResource(
            classLoader = classLoader,
            resourceName = PostgresVersionResourceName,
        ),
    )

    fun verifyArtifactVersionResources(
        classLoader: ClassLoader? = AdminBackendBuildInfo::class.java.classLoader,
        verifyAgainstGenerated: (VerifiedAdminArtifactVersionResources) -> Unit,
    ): VerifiedAdminArtifactVersionResources {
        val verified = readAndVerifyVersionResources(classLoader)
        verifyAgainstGenerated(verified)
        return verified
    }

    fun verifyPrePoolVersionResources(
        classLoader: ClassLoader? = AdminBackendBuildInfo::class.java.classLoader,
    ): VerifiedAdminArtifactVersionResources = verifyArtifactVersionResources(
        classLoader = classLoader,
    ) { resources ->
        verifyGeneratedArtifactVersionResourceBytes(
            applicationResourceName = resources.application.resourceName,
            applicationResourceBytes = resources.application.rawBytesCopy(),
            postgresVersionResourceBytes = resources.postgresSchema.rawBytesCopy(),
        )
    }

    private fun readUniqueLfVersionResource(
        classLoader: ClassLoader?,
        resourceName: String,
    ): VerifiedAdminVersionResource {
        val resolvedClassLoader = checkNotNull(classLoader) {
            "ClassLoader is unavailable while reading required artifact version resource '$resourceName'."
        }
        val resourceUrls = buildList<URL> {
            val entries = resolvedClassLoader.getResources(resourceName)
            while (entries.hasMoreElements()) {
                add(entries.nextElement())
            }
        }
        check(resourceUrls.size == 1) {
            if (resourceUrls.isEmpty()) {
                "Required artifact version resource '$resourceName' is missing from the classpath."
            } else {
                "Expected exactly one classpath resource '$resourceName', found ${resourceUrls.size}: " +
                    resourceUrls.joinToString(separator = ", ")
            }
        }
        val rawBytes: ByteArray = resourceUrls.single().openStream().use { stream ->
            stream.readNBytes(MaxVersionResourceBytes + 1)
        }
        check(rawBytes.size <= MaxVersionResourceBytes) {
            "Artifact version resource '$resourceName' exceeds maximum allowed size ($MaxVersionResourceBytes bytes)."
        }
        val decodedValue = decodeExactLfVersionBytes(
            resourceName = resourceName,
            rawBytes = rawBytes,
        )
        return VerifiedAdminVersionResource(
            resourceName = resourceName,
            value = decodedValue,
            rawBytes = rawBytes,
        )
    }
}
