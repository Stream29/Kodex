package io.github.stream29.kodex.app.backend.persistence.schema

private const val CloudVersionResourceName: String = "kodex-cloud-version.txt"
private const val AdminVersionResourceName: String = "kodex-admin-version.txt"
private const val PostgresVersionResourceName: String = "kodex-postgres-version.txt"

/**
 * Verifies raw artifact version resource bytes against the module-internal generated
 * application version (`A + LF`) and PostgreSQL schema version (`D + LF`) without touching a database.
 */
public fun verifyGeneratedArtifactVersionResourceBytes(
    applicationResourceName: String,
    applicationResourceBytes: ByteArray,
    postgresVersionResourceBytes: ByteArray,
) {
    require(
        applicationResourceName == CloudVersionResourceName ||
            applicationResourceName == AdminVersionResourceName,
    ) {
        "Unsupported application version resource name '$applicationResourceName'; " +
            "expected '$CloudVersionResourceName' or '$AdminVersionResourceName'."
    }
    val expectedApplicationVersion = GeneratedKodexPersistenceVersions.applicationVersionCanonical
    val expectedApplicationBytes = "$expectedApplicationVersion\n".encodeToByteArray()
    check(applicationResourceBytes.contentEquals(expectedApplicationBytes)) {
        "Artifact version resource '$applicationResourceName' raw bytes do not match generated application version '$expectedApplicationVersion' + LF."
    }
    val expectedSchemaVersion = GeneratedKodexPersistenceVersions.schemaVersionCanonical
    val expectedSchemaBytes = "$expectedSchemaVersion\n".encodeToByteArray()
    check(postgresVersionResourceBytes.contentEquals(expectedSchemaBytes)) {
        "Artifact version resource '$PostgresVersionResourceName' raw bytes do not match generated PostgreSQL schema version '$expectedSchemaVersion' + LF."
    }
}
