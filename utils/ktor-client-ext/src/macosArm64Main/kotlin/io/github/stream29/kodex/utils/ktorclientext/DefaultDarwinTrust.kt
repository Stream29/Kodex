package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.engine.darwin.DarwinClientEngineConfig

// Leave the system's default server trust policy in effect in every normal build.
internal fun DarwinClientEngineConfig.configureDarwinTrust() = Unit
