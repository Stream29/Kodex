package io.github.stream29.kodex.tool.spawnterminal

import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.jvm.JvmInline
import kotlin.uuid.Uuid

/** Canonical unpadded base64url representation of a 128-bit terminal identifier. */
@JvmInline
@Serializable
public value class EnvironmentTerminalRef(public val value: String) {
    init {
        require(isValid(value)) { "Invalid environment terminal reference" }
    }

    public companion object {
        /** Allocates an opaque reference without encoding a host or transport identifier. */
        public fun random(): EnvironmentTerminalRef =
            EnvironmentTerminalRef(Base64.UrlSafe.encode(Uuid.random().toByteArray()).trimEnd('='))

        public fun isValid(text: String): Boolean =
            text.length == 22 && text.last() in "AQgw" &&
                text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
    }
}
