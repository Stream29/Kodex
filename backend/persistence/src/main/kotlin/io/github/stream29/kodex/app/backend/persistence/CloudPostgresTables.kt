package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import org.jetbrains.exposed.v1.core.Table

// DML mappings only. The versioned PostgreSQL schema owns constraints and indexes.
internal object CloudBackendMetadataTable : Table("cloud_backend_metadata") {
    val singletonKey = integer("singleton_key")
    val backendInstanceId = text("backend_instance_id")
    val createdAt = instantWithTimeZone("created_at")

    override val primaryKey = PrimaryKey(singletonKey)
}

internal object CloudEnvironmentShellsTable : Table("cloud_environment_shells") {
    val environmentId = text("environment_id")
    val name = text("name")
    val baseShell = text("base_shell")
    val script = text("script")
    val description = text("description").default("")
    val createdAt = instantWithTimeZone("created_at")
    val updatedAt = instantWithTimeZone("updated_at")

    override val primaryKey = PrimaryKey(environmentId, name)
}
