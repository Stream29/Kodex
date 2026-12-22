package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.io.files.Path

/** Default client-side Kodex home directory (`~/.kodex`), distinct from the cloud backend `--home`. */
internal val KodexHome: Path get() = Path(requireUserHomeDirectory(), ".kodex")
