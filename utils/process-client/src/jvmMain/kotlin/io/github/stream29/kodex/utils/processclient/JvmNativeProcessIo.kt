package io.github.stream29.kodex.utils.processclient

@NativeProcessAdapterApi
public actual fun adoptNativeProcessStream(handle: Long, terminal: Boolean): NativeProcessStream {
    throw UnsupportedOperationException("Raw native process handles are not supported on JVM.")
}

@NativeProcessAdapterApi
public actual fun watchNativeProcessExit(process: Long, processTree: Long): NativeProcessExit {
    throw UnsupportedOperationException("Raw native process handles are not supported on JVM.")
}
