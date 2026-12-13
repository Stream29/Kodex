package io.github.stream29.kodex.clientagent

// Ktor 3.6.2 Native CIO server uses stateless RawWebSocketCommonKt.writeFrame, which emits opcode
// 0x2 instead of RFC 6455 continuation opcode 0x0 on subsequent Frame.Binary fragments; strict
// native clients such as Darwin NSURLSessionWebSocketTask reject that server-side protocol bug.
internal actual val mockWsServerSupportsFragmentedBinary: Boolean = false
