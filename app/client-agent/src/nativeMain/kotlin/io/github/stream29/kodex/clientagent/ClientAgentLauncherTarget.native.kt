@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package io.github.stream29.kodex.clientagent

import kotlin.native.CpuArchitecture
import kotlin.native.OsFamily
import kotlin.native.Platform

internal actual fun currentLauncherTarget(): String? = when (Platform.osFamily) {
    OsFamily.LINUX -> when (Platform.cpuArchitecture) {
        CpuArchitecture.X64 -> "linux-x64"
        CpuArchitecture.ARM64 -> "linux-arm64"
        else -> null
    }
    OsFamily.MACOSX -> "macos-arm64"
    OsFamily.WINDOWS -> "windows-x64"
    else -> null
}
