package io.github.stream29.kodex.clientagent

import kotlinx.io.files.Path

/** JVM library calls do not have a Native CLI launch image. */
internal actual fun daemonLaunchImage(path: Path, executable: Boolean): DaemonImageId? =
    error("Daemon launcher admission requires a Native CLI.")
