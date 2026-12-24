package io.github.stream29.kodex.utils.localstorage

internal const val MaxNamespaceLength = 64
internal const val MaxKeyLength = 128
internal const val MaxValueBytes = 65_536
internal const val MaxNamespaceKeys = 256
internal const val MaxNamespaceBytes = 524_288

private val namespacePattern = Regex("[a-z][a-z0-9._-]{0,${MaxNamespaceLength - 1}}")
private val keyPattern = Regex("[a-zA-Z0-9._:-]{1,$MaxKeyLength}")
private val backendKeyPattern = Regex("[a-zA-Z0-9._-]{1,$MaxKeyLength}")

internal fun validateNamespace(scope: LocalStorageScope, namespace: String) {
    if (scope is LocalStorageScope.Backend && !backendKeyPattern.matches(scope.backendKey)) {
        throw LocalStorageValidationException("Invalid client local backend key.")
    }
    if (!namespacePattern.matches(namespace)) throw LocalStorageValidationException("Invalid client local namespace.")
}

internal fun validateKey(key: String) {
    if (!keyPattern.matches(key)) throw LocalStorageValidationException("Invalid client local entry key.")
}

internal fun validateValue(value: String) = validateValueSize(value.encodeToByteArray().size)

internal fun validateConditionalValues(expected: String?, value: String?) {
    try {
        expected?.encodeToByteArray(throwOnInvalidSequence = true)
        if (value != null) validateValueSize(value.encodeToByteArray(throwOnInvalidSequence = true).size)
    } catch (_: CharacterCodingException) {
        throw LocalStorageValidationException("Client local text cannot be encoded as UTF-8.")
    }
}

private fun validateValueSize(size: Int) {
    if (size > MaxValueBytes) {
        throw LocalStorageValidationException("Client local value exceeds 64 KiB.")
    }
}

internal fun validateCapacity(entries: Map<String, String>) {
    if (entries.size > MaxNamespaceKeys || entries.values.sumOf { it.encodeToByteArray().size } > MaxNamespaceBytes) {
        throw LocalStorageCapacityException()
    }
}
