package io.github.stream29.kodex.cli.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheAccountScope
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheClearOutcome
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheDatabaseFileName
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheLocation
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheOpenConfig
import io.github.stream29.kodex.frontend.rpc.cache.openClientCacheStore
import io.github.stream29.kodex.frontend.rpc.cache.useAsync
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform

internal const val KodexCacheDirEnvironmentVariable: String = "KODEX_CACHE_DIR"
internal const val LocalAppDataEnvironmentVariable: String = "LOCALAPPDATA"

internal const val OfflineLogoutCacheNotice: String =
    "Local history cache was not deleted because offline 'kodex config logout' cannot verify the account identity; " +
        "cached entries expire automatically and remain subject to server authorization."

internal const val UnconfirmedCacheClearNotice: String =
    "Local history cache deletion could not be confirmed; cached entries expire automatically and remain subject to server authorization."

private val NativeClientCacheLogger = KotlinLogging.logger {}

@OptIn(ExperimentalNativeApi::class)
private fun isWindowsCliCacheHost(): Boolean = Platform.osFamily == OsFamily.WINDOWS

/**
 * Resolves the native client cache directory using the fixed precedence:
 * `KODEX_CACHE_DIR` -> Windows `%LOCALAPPDATA%\kodex\cache` -> `<KodexHome>/cache`.
 *
 * Pure path resolution: never creates directories, scans files, or deletes database/WAL/SHM files.
 */
internal fun resolveNativeClientCacheDirectory(
    env: (String) -> String? = ::environmentVariable,
    isWindows: Boolean = isWindowsCliCacheHost(),
    defaultHome: () -> Path? = { runCatching { KodexHome }.getOrNull() },
): Path? {
    val explicit = env(KodexCacheDirEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
    if (explicit != null) {
        if ('\u0000' in explicit) return null
        return Path(explicit)
    }
    if (isWindows) {
        val localAppData = env(LocalAppDataEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
        if (localAppData != null) {
            if ('\u0000' in localAppData) return null
            return Path(localAppData, "kodex", "cache")
        }
    }
    val home = try {
        defaultHome()
    } catch (_: Exception) {
        null
    } ?: return null
    if ('\u0000' in home.toString()) return null
    return Path(home, "cache")
}

/**
 * Resolves the isolated native `client-cache.db` placement (`SqliteRecoveryPolicy.Strict` via
 * [ClientCacheLocation.NativePersistent]). Returns `null` to bypass caching when no safe path is
 * available.
 */
internal fun resolveNativeClientCacheLocation(
    env: (String) -> String? = ::environmentVariable,
    isWindows: Boolean = isWindowsCliCacheHost(),
    defaultHome: () -> Path? = { runCatching { KodexHome }.getOrNull() },
): ClientCacheLocation.NativePersistent? {
    val cacheDir = resolveNativeClientCacheDirectory(
        env = env,
        isWindows = isWindows,
        defaultHome = defaultHome,
    ) ?: return null
    val dbPath = Path(cacheDir, ClientCacheDatabaseFileName).toString()
    return try {
        ClientCacheLocation.NativePersistent(dbPath)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * Clears one verified account partition in the native SQLite cache store (`Strict` recovery).
 *
 * When [accountScope] is `null` (such as an offline `kodex config logout` where `auth.yml` does
 * not carry verified backend/tenant/user identity), returns [ClientCacheClearOutcome.Unconfirmed]
 * immediately without opening SQLite, touching other accounts' partitions, or deleting files.
 */
internal suspend fun clearVerifiedNativeClientCacheAccount(
    accountScope: ClientCacheAccountScope?,
    location: ClientCacheLocation.NativePersistent? = resolveNativeClientCacheLocation(),
): ClientCacheClearOutcome {
    if (accountScope == null) {
        return ClientCacheClearOutcome.Unconfirmed(
            "Offline logout cannot verify the account identity.",
        )
    }
    if (location == null) {
        return ClientCacheClearOutcome.Unconfirmed(
            "Native client cache location is unavailable.",
        )
    }
    return try {
        openClientCacheStore(ClientCacheOpenConfig(location)).useAsync { store ->
            store.clearAccount(accountScope)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        NativeClientCacheLogger.warn(failure) { "Failed to clear verified native client cache account." }
        ClientCacheClearOutcome.Unconfirmed(
            failure.message ?: "Failed to clear native client cache account.",
        )
    }
}
