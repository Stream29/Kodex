package io.github.stream29.kodex.utils.localstorage

import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.io.files.Path

internal actual fun defaultClientStateNativePath(): String =
    Path(requireUserHomeDirectory(), ".kodex", "$ClientStateDbName.db").toString()
