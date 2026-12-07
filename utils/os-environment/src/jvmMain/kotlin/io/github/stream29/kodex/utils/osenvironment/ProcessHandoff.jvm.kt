package io.github.stream29.kodex.utils.osenvironment

public actual fun currentNativeExecutablePath(): String? = null

public actual fun handoffProcess(executable: String, arguments: List<String>, environment: Map<String, String?>): Int {
    val builder = ProcessBuilder(listOf(executable) + arguments).inheritIO()
    for ((name, value) in environment) {
        if (value == null) builder.environment().remove(name) else builder.environment()[name] = value
    }
    return builder.start().waitFor()
}
