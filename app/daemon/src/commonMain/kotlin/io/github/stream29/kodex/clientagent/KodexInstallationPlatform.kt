package io.github.stream29.kodex.clientagent

/**
 * Returns the host platform's single [KodexInstallationPlatformPort] primitive implementation.
 *
 * Native targets provide local POSIX (`posixMain`/`linuxMain`/`macosMain`) or Windows 10 1809+
 * NTFS (`mingwMain`) primitives; JVM (`jvmMain`) provides a strictly read-only, unmanaged port
 * that refuses all installation locking and mutation.
 */
internal expect fun kodexInstallationPlatform(): KodexInstallationPlatformPort
