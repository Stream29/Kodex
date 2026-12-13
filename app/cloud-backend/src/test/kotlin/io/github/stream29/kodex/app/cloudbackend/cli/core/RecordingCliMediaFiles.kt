package io.github.stream29.kodex.app.cloudbackend.cli.core

internal class RecordingCliMediaFiles(
    private val onRead: (CliMediaTarget, String, Long) -> ByteArray? = { _, _, _ -> error("Unexpected media read.") },
) : CliMediaFiles {
    data class Read(val target: CliMediaTarget, val path: String, val maxBytes: Long)
    data class Write(val target: CliMediaTarget, val path: String, val bytes: ByteArray)

    val reads = mutableListOf<Read>()
    val writes = mutableListOf<Write>()

    override suspend fun read(target: CliMediaTarget, path: String, maxBytes: Long): ByteArray? {
        reads += Read(target, path, maxBytes)
        return onRead(target, path, maxBytes)
    }

    override suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String {
        writes += Write(target, homeRelativePath, bytes)
        return "/daemon-kodex-home/$homeRelativePath"
    }
}
