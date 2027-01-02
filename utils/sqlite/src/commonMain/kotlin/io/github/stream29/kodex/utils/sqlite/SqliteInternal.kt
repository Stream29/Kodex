package io.github.stream29.kodex.utils.sqlite

internal fun normalizeSqliteZero(value: Double): Double =
    if (value == 0.0) 0.0 else value

internal fun parseSqliteDoubleString(raw: String): Double = when (raw) {
    "Inf", "+Inf", "Infinity", "+Infinity" -> Double.POSITIVE_INFINITY
    "-Inf", "-Infinity" -> Double.NEGATIVE_INFINITY
    else -> normalizeSqliteZero(raw.toDouble())
}

internal fun parseSqliteLongString(raw: String): Long = raw.trim().toLong()

internal fun resolveMigrationPlan(
    currentVersion: Int,
    schema: SqliteSchema,
): List<SqliteMigration>? {
    if (currentVersion == schema.version) return emptyList()
    if (currentVersion <= 0 || currentVersion > schema.version) return null
    val byFrom = schema.migrations.associateBy { it.fromVersion }
    val plan = mutableListOf<SqliteMigration>()
    var cursor = currentVersion
    while (cursor < schema.version) {
        val step = byFrom[cursor] ?: return null
        if (step.toVersion <= cursor || step.toVersion > schema.version) return null
        plan += step
        cursor = step.toVersion
    }
    return plan
}
