package io.github.stream29.kodex.utils.shellclient

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform

internal actual val shellHostPlatform: ShellHostPlatform
    @OptIn(ExperimentalNativeApi::class)
    get() = if (Platform.osFamily == OsFamily.MACOSX) ShellHostPlatform.Macos else ShellHostPlatform.Linux

internal actual fun encodeShellOperand(
    value: String,
    isScript: Boolean,
    isWindowsCmdTail: Boolean,
): String = value
