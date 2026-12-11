package io.github.stream29.kodex.rpc.local

/** Client-owned connectivity, never a backend lifecycle-management capability. */
public enum class BackendConnectionState { Connected, Reconnecting, Failed }
