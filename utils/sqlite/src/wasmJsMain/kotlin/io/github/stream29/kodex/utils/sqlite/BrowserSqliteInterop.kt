@file:OptIn(ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.sqlite

import io.github.stream29.kodex.utils.browser.browserUint8ArrayFromByteArray
import io.github.stream29.kodex.utils.browser.browserUint8ArrayLength
import io.github.stream29.kodex.utils.browser.copyBrowserBytes
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsBigInt
import kotlin.js.JsBoolean
import kotlin.js.JsException
import kotlin.js.JsNumber
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.get
import kotlin.js.set
import kotlin.js.toBoolean
import kotlin.js.toDouble
import kotlin.js.toJsBigInt
import kotlin.js.toJsNumber
import kotlin.js.toJsString
import kotlin.js.toLong
import kotlin.js.unsafeCast
import kotlinx.browser.window
import org.w3c.dom.Document
import org.w3c.dom.Location
import org.w3c.dom.MODULE
import org.w3c.dom.WorkerOptions
import org.w3c.dom.WorkerType
import org.w3c.dom.url.URL

@JsName("globalThis")
internal external object JsGlobalThis : JsAny {
    val kodexBrowserAuth: KodexBrowserAuthBridge?
    val document: Document?
    val location: Location?
    val navigator: JsLocksNavigator?
    val BroadcastChannel: JsAny?
    val crypto: JsCrypto?
}

internal external interface KodexBrowserAuthBridge : JsAny { val baseUrl: JsAny? }
internal external interface JsLocksNavigator : JsAny { val locks: JsLockManager? }
internal external interface JsLockManager : JsAny { fun request(name: String, options: JsLockOptions, callback: () -> Promise<JsAny?>): Promise<JsAny?> }
internal external interface JsLockOptions : JsAny { var mode: String; var signal: JsAny }
internal external interface JsCrypto : JsAny { fun randomUUID(): String }

@JsName("Object") private external fun jsAsObject(value: JsAny): JsAny
@JsName("Object") internal external class JsObject : JsAny { companion object { @JsName("is") fun sameValue(a: JsAny?, b: JsAny?): Boolean } }
@JsName("Reflect") internal external object JsReflect : JsAny { fun get(target: JsAny, propertyKey: JsAny): JsAny? }
@JsName("Function") internal external class JsFunction : JsAny
@JsName("Array") internal external object JsArrayStatics : JsAny { fun isArray(value: JsAny?): Boolean }
@JsName("Number") internal external object JsNumberStatics : JsAny { fun isSafeInteger(value: JsAny?): Boolean }
@JsName("Number") private external fun jsToNumber(value: JsAny): Double
@JsName("String") private external fun jsToString(value: JsAny): String
@JsName("JSON") private external object JsJson : JsAny { fun parse(text: String): JsAny? }
@JsName("Error") internal external class JsError : JsAny { val message: String }

internal external interface JsMigration : JsAny { var fromVersion: Int; var toVersion: Int; var statements: JsArray<JsString> }
internal external interface JsSchema : JsAny { var version: Int; var createStatements: JsArray<JsString>; var migrations: JsArray<JsMigration> }
internal external interface JsWorkerConfig : JsAny {
    var memory: Boolean; var name: String; var poolDirectory: String
    var durabilityPolicy: String; var recoveryPolicy: String; var incrementalVacuum: Boolean; var schema: JsSchema
}
internal external interface JsStatement : JsAny { var sql: String; var params: JsArray<JsAny?>; var expectRows: Boolean }
internal external interface JsWireError : JsAny { var kind: JsAny?; var sqliteCode: JsAny?; var message: JsAny? }
internal external interface JsMessage : JsAny {
    var id: JsAny?; var type: JsAny?; var config: JsWorkerConfig?; var statements: JsAny?; var transactional: JsAny?
    var ok: JsAny?; var result: JsAny?; var results: JsAny?; var persistent: JsAny?; var error: JsAny?; var fatal: JsAny?
    var senderId: JsAny?; var targetId: JsAny?; var epoch: JsAny?; var targetEpoch: JsAny?
}
private external interface JsManifestNode : JsAny {
    val release: JsAny?; val model: JsAny?; val schema: JsAny?; val protocol: JsAny?
    val assets: JsAny?; val role: JsAny?; val path: JsAny?; val url: JsAny?
}

internal inline fun <T : JsAny> jsObj(block: T.() -> Unit): T = JsObject().unsafeCast<T>().apply(block)
internal fun setTimeoutMs(delayMs: Int, block: () -> Unit): Int = window.setTimeout({ block(); null }, delayMs)
internal fun isJsPlainObject(value: JsAny?): Boolean =
    value != null && JsObject.sameValue(jsAsObject(value), value) && value !is JsFunction && !JsArrayStatics.isArray(value)
internal fun JsAny?.asStringOrNull(): String? = if (this is JsString) toString() else null
internal fun JsAny?.asBooleanOrNull(): Boolean? = if (this is JsBoolean) toBoolean() else null
internal fun JsAny?.asIntOrNull(): Int? =
    if (this is JsNumber && JsNumberStatics.isSafeInteger(this)) toDouble().takeIf { it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt() else null

internal fun moduleWorkerOptions(): WorkerOptions = jsObj { type = WorkerType.MODULE }
internal fun buildLockOptions(signal: JsAny): JsLockOptions = jsObj { mode = "exclusive"; this.signal = signal }

internal fun buildWorkerConfig(config: SqliteOpenConfig): JsWorkerConfig {
    val createStmts = JsArray<JsString>()
    config.schema.createStatements.forEachIndexed { i, sql -> createStmts[i] = sql.toJsString() }
    val migrations = JsArray<JsMigration>()
    config.schema.migrations.forEachIndexed { m, migration ->
        val stmts = JsArray<JsString>()
        migration.statements.forEachIndexed { s, sql -> stmts[s] = sql.toJsString() }
        migrations[m] = jsObj { fromVersion = migration.fromVersion; toVersion = migration.toVersion; statements = stmts }
    }
    val persistent = config.location as? SqliteLocation.Persistent
    return jsObj {
        memory = config.location is SqliteLocation.Memory
        name = persistent?.name ?: "memory"
        poolDirectory = persistent?.browserPoolDirectory ?: ""
        durabilityPolicy = if (config.durability == SqliteDurabilityPolicy.Normal) "normal" else "full"
        recoveryPolicy = if (config.recovery == SqliteRecoveryPolicy.Rebuild) "rebuild" else "strict"
        incrementalVacuum = config.incrementalVacuum
        schema = jsObj { version = config.schema.version; createStatements = createStmts; this.migrations = migrations }
    }
}

internal fun buildJsStatements(statements: List<SqlStatement>): JsArray<JsStatement> {
    val jsStatements = JsArray<JsStatement>()
    statements.forEachIndexed { i, statement ->
        val jsParams = JsArray<JsAny?>()
        statement.params.forEachIndexed { p, param ->
            jsParams[p] = when (param) {
                SqlValue.Null -> null
                is SqlValue.Int64 -> param.value.toJsBigInt()
                is SqlValue.Float64 -> normalizeSqliteZero(param.value).toJsNumber()
                is SqlValue.Text -> param.value.toJsString()
                is SqlValue.Blob -> browserUint8ArrayFromByteArray(param.value)
            }
        }
        jsStatements[i] = jsObj { sql = statement.sql; params = jsParams; expectRows = statement is SqlStatement.Query }
    }
    return jsStatements
}

internal fun buildWireError(failure: SqliteBatchFailure): JsWireError = jsObj {
    kind = failure.kind.wireName.toJsString()
    sqliteCode = failure.sqliteCode?.toJsNumber()
    message = failure.message.toJsString()
}

internal fun parseWireError(raw: JsAny?, fallbackMessage: String): SqliteBatchFailure {
    if (raw != null && isJsPlainObject(raw)) {
        val fields = raw.unsafeCast<JsWireError>()
        val kindRaw = fields.kind.asStringOrNull()
        if (kindRaw != null) {
            return SqliteBatchFailure(
                kind = parseSqliteWorkerErrorKind(kindRaw),
                sqliteCode = fields.sqliteCode.asIntOrNull(),
                message = fields.message.asStringOrNull()?.takeIf(String::isNotEmpty) ?: fallbackMessage,
            )
        }
    }
    return ioFailure(
        when (raw) {
            is JsError -> raw.message.ifEmpty { fallbackMessage }
            is JsString -> raw.toString().ifEmpty { fallbackMessage }
            else -> fallbackMessage
        },
    )
}

internal fun normalizeThrowableToFailure(error: Throwable, fallbackMessage: String): SqliteBatchFailure = when (error) {
    is SqliteWorkerFailureCarrier -> error.failure
    is JsException -> parseWireError(error.thrownValue, error.message?.takeIf(String::isNotEmpty) ?: fallbackMessage)
    else -> ioFailure(error.message?.takeIf(String::isNotEmpty) ?: fallbackMessage)
}

internal class SqliteWorkerFailureCarrier(val failure: SqliteBatchFailure) : RuntimeException(failure.message)

internal fun validateBatchResults(rawResults: JsAny?, expectedStatementCount: Int): List<List<SqlRow>>? {
    if (rawResults == null || !JsArrayStatics.isArray(rawResults)) return null
    val jsResults = rawResults.unsafeCast<JsArray<JsAny?>>()
    if (jsResults.length != expectedStatementCount) return null
    return List(expectedStatementCount) { stmtIndex ->
        val rawRows = jsResults[stmtIndex]?.takeIf { JsArrayStatics.isArray(it) } ?: return null
        val jsRows = rawRows.unsafeCast<JsArray<JsAny?>>()
        List(jsRows.length) { rowIndex ->
            val rawRow = jsRows[rowIndex]?.takeIf { JsArrayStatics.isArray(it) } ?: return null
            BrowserSqlRow(rawRow.unsafeCast<JsArray<JsAny?>>())
        }
    }
}

internal fun resolveBrowserSqliteWorkerUrl(): String {
    val rawBase = JsGlobalThis.kodexBrowserAuth?.baseUrl.asStringOrNull()?.takeIf(String::isNotEmpty)
        ?: throw IllegalStateException("Browser deployment base URL (kodexBrowserAuth.baseUrl) is missing or invalid.")
    val parsedBase = try {
        URL(rawBase)
    } catch (failure: Throwable) {
        throw IllegalStateException("Browser deployment base URL is malformed: ${failure.message.orEmpty()}", failure)
    }
    val baseHref = validateDeploymentBaseUrlComponents(
        JsGlobalThis.location?.origin, rawBase, parsedBase.protocol, parsedBase.origin,
        parsedBase.username, parsedBase.password, parsedBase.pathname, parsedBase.search, parsedBase.hash,
    )
    val doc = JsGlobalThis.document ?: throw IllegalStateException("Browser document is unavailable.")
    val assetMode = doc.documentElement?.getAttribute("data-asset-mode")
    val manifestRaw = doc.getElementById("kodex-shell-manifest")?.textContent
    val dataSqliteWorker = doc.getElementById("kodex-app")?.getAttribute("data-sqlite-worker")
    val (manifestValid, workerUrls) = if (assetMode?.trim() == "production") parseProductionSqliteManifest(manifestRaw) else false to emptyList()
    val relativePath = resolveSqliteWorkerRelativePath(assetMode, manifestRaw, manifestValid, workerUrls, dataSqliteWorker)
    val resolved = try {
        URL(relativePath, baseHref)
    } catch (failure: Throwable) {
        throw IllegalStateException("Failed to resolve SQLite worker URL: ${failure.message.orEmpty()}", failure)
    }
    val expectedHref = baseHref + relativePath.removePrefix("./")
    check(resolved.origin == parsedBase.origin && resolved.search.isEmpty() && resolved.hash.isEmpty() && resolved.href == expectedHref) {
        "Resolved SQLite worker URL escaped verified deployment base."
    }
    return resolved.href
}

private fun parseProductionSqliteManifest(manifestRaw: String?): Pair<Boolean, List<String>> {
    val trimmed = manifestRaw?.trim()?.takeIf { it.isNotEmpty() && it != "{}" } ?: return false to emptyList()
    val root = runCatching { JsJson.parse(trimmed) }.getOrNull()
    if (root == null || !isJsPlainObject(root)) return false to emptyList()
    val manifest = root.unsafeCast<JsManifestNode>()
    if (!isHex64Lower(manifest.release.asStringOrNull())) return false to emptyList()
    val rawModel = manifest.model?.takeIf(::isJsPlainObject) ?: return false to emptyList()
    val model = rawModel.unsafeCast<JsManifestNode>()
    val schema = model.schema
    if (schema !is JsNumber || schema.toDouble() != 1.0) return false to emptyList()
    if (model.protocol.asStringOrNull()?.trim().isNullOrEmpty()) return false to emptyList()
    val rawAssets = model.assets?.takeIf { JsArrayStatics.isArray(it) } ?: return false to emptyList()
    val assets = rawAssets.unsafeCast<JsArray<JsAny?>>()
    val workerUrls = mutableListOf<String>()
    for (i in 0 until assets.length) {
        val rawAsset = assets[i]?.takeIf(::isJsPlainObject) ?: continue
        val asset = rawAsset.unsafeCast<JsManifestNode>()
        if (asset.role.asStringOrNull() == "sqlite-worker") {
            val path = asset.path.asStringOrNull() ?: return false to emptyList()
            val url = asset.url.asStringOrNull() ?: return false to emptyList()
            if (path != url) return false to emptyList()
            workerUrls.add(url)
        }
    }
    return true to workerUrls
}

internal class BrowserSqlRow(private val jsRow: JsArray<JsAny?>) : SqlRow {
    override val columnCount: Int = jsRow.length

    private fun checkBounds(columnIndex: Int) {
        if (columnIndex !in 0 until columnCount) {
            throw IndexOutOfBoundsException("Column index $columnIndex out of bounds for columnCount=$columnCount.")
        }
    }

    override fun isNull(columnIndex: Int): Boolean { checkBounds(columnIndex); return jsRow[columnIndex] == null }
    override fun getLong(columnIndex: Int): Long = getLongOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")
    override fun getDouble(columnIndex: Int): Double = getDoubleOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")
    override fun getString(columnIndex: Int): String = getStringOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")
    override fun getBlob(columnIndex: Int): ByteArray = getBlobOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getLongOrNull(columnIndex: Int): Long? {
        checkBounds(columnIndex)
        val value = jsRow[columnIndex] ?: return null
        return when {
            value is JsBigInt -> value.toLong()
            value is JsNumber && JsNumberStatics.isSafeInteger(value) -> value.toDouble().toLong()
            else -> parseSqliteLongString(jsToString(value))
        }
    }

    override fun getDoubleOrNull(columnIndex: Int): Double? {
        checkBounds(columnIndex)
        val value = jsRow[columnIndex] ?: return null
        return when (value) {
            is JsNumber -> normalizeSqliteZero(value.toDouble())
            is JsBigInt -> normalizeSqliteZero(jsToNumber(value))
            is JsString -> parseSqliteDoubleString(value.toString())
            else -> normalizeSqliteZero(jsToNumber(value))
        }
    }

    override fun getStringOrNull(columnIndex: Int): String? {
        checkBounds(columnIndex)
        val value = jsRow[columnIndex] ?: return null
        return if (value is JsString) value.toString() else jsToString(value)
    }

    override fun getTextOrNull(columnIndex: Int): String? {
        checkBounds(columnIndex)
        return (jsRow[columnIndex] as? JsString)?.toString()
    }

    override fun getBlobOrNull(columnIndex: Int): ByteArray? {
        checkBounds(columnIndex)
        val value = jsRow[columnIndex] ?: return null
        val size = browserUint8ArrayLength(value)
        check(size >= 0) { "Column $columnIndex is not a BLOB." }
        return ByteArray(size).also { copyBrowserBytes(value, 0, it, 0, size) }
    }
}
