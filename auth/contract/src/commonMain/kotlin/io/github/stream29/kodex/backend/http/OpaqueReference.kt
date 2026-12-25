package io.github.stream29.kodex.backend.http

public actual fun isBusinessOpaqueReference(text: String): Boolean =
    text.length == 22 && text.last() in "AQgw" &&
        text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
