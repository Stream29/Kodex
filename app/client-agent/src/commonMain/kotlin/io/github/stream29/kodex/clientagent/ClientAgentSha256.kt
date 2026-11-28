package io.github.stream29.kodex.clientagent

internal fun sha256Hex(input: ByteArray): String {
    val digest = sha256Bytes(input)
    val chars = CharArray(digest.size * 2)
    for (i in digest.indices) {
        val value = digest[i].toInt() and 0xFF
        chars[i * 2] = HexDigits[value ushr 4]
        chars[i * 2 + 1] = HexDigits[value and 0x0F]
    }
    return chars.concatToString()
}

private fun sha256Bytes(input: ByteArray): ByteArray {
    val bitLength = input.size.toLong() * 8L
    val paddingLength = ((56 - (input.size + 1) % Sha256BlockSize) + Sha256BlockSize) % Sha256BlockSize
    val padded = ByteArray(input.size + 1 + paddingLength + Sha256LengthFieldSize)
    input.copyInto(padded)
    padded[input.size] = 0x80.toByte()
    for (index in 0 until Sha256LengthFieldSize) {
        padded[padded.lastIndex - index] = (bitLength ushr (index * 8)).toByte()
    }

    var a = 0x6a09e667
    var b = 0xbb67ae85.toInt()
    var c = 0x3c6ef372
    var d = 0xa54ff53a.toInt()
    var e = 0x510e527f
    var f = 0x9b05688c.toInt()
    var g = 0x1f83d9ab
    var h = 0x5be0cd19
    val words = IntArray(Sha256WordCount)

    for (blockStart in 0 until padded.size step Sha256BlockSize) {
        for (index in 0 until 16) {
            val offset = blockStart + index * 4
            words[index] = ((padded[offset].toInt() and 0xff) shl 24) or
                ((padded[offset + 1].toInt() and 0xff) shl 16) or
                ((padded[offset + 2].toInt() and 0xff) shl 8) or
                (padded[offset + 3].toInt() and 0xff)
        }
        for (index in 16 until Sha256WordCount) {
            val smallSigma0 = words[index - 15].rotateRight(7) xor
                words[index - 15].rotateRight(18) xor (words[index - 15] ushr 3)
            val smallSigma1 = words[index - 2].rotateRight(17) xor
                words[index - 2].rotateRight(19) xor (words[index - 2] ushr 10)
            words[index] = words[index - 16] + smallSigma0 + words[index - 7] + smallSigma1
        }

        var workingA = a
        var workingB = b
        var workingC = c
        var workingD = d
        var workingE = e
        var workingF = f
        var workingG = g
        var workingH = h
        for (index in 0 until Sha256WordCount) {
            val bigSigma1 = workingE.rotateRight(6) xor workingE.rotateRight(11) xor workingE.rotateRight(25)
            val choose = (workingE and workingF) xor (workingE.inv() and workingG)
            val temporary1 = workingH + bigSigma1 + choose + Sha256RoundConstants[index] + words[index]
            val bigSigma0 = workingA.rotateRight(2) xor workingA.rotateRight(13) xor workingA.rotateRight(22)
            val majority = (workingA and workingB) xor (workingA and workingC) xor (workingB and workingC)
            val temporary2 = bigSigma0 + majority

            workingH = workingG
            workingG = workingF
            workingF = workingE
            workingE = workingD + temporary1
            workingD = workingC
            workingC = workingB
            workingB = workingA
            workingA = temporary1 + temporary2
        }

        a += workingA
        b += workingB
        c += workingC
        d += workingD
        e += workingE
        f += workingF
        g += workingG
        h += workingH
    }

    val digest = ByteArray(32)
    val state = intArrayOf(a, b, c, d, e, f, g, h)
    for (index in state.indices) {
        val value = state[index]
        val offset = index * 4
        digest[offset] = (value ushr 24).toByte()
        digest[offset + 1] = (value ushr 16).toByte()
        digest[offset + 2] = (value ushr 8).toByte()
        digest[offset + 3] = value.toByte()
    }
    return digest
}

private const val HexDigits: String = "0123456789abcdef"
private const val Sha256BlockSize: Int = 64
private const val Sha256LengthFieldSize: Int = 8
private const val Sha256WordCount: Int = 64

private val Sha256RoundConstants: IntArray = intArrayOf(
    0x428a2f98,
    0x71374491,
    0xb5c0fbcf.toInt(),
    0xe9b5dba5.toInt(),
    0x3956c25b,
    0x59f111f1,
    0x923f82a4.toInt(),
    0xab1c5ed5.toInt(),
    0xd807aa98.toInt(),
    0x12835b01,
    0x243185be,
    0x550c7dc3,
    0x72be5d74,
    0x80deb1fe.toInt(),
    0x9bdc06a7.toInt(),
    0xc19bf174.toInt(),
    0xe49b69c1.toInt(),
    0xefbe4786.toInt(),
    0x0fc19dc6,
    0x240ca1cc,
    0x2de92c6f,
    0x4a7484aa,
    0x5cb0a9dc,
    0x76f988da,
    0x983e5152.toInt(),
    0xa831c66d.toInt(),
    0xb00327c8.toInt(),
    0xbf597fc7.toInt(),
    0xc6e00bf3.toInt(),
    0xd5a79147.toInt(),
    0x06ca6351,
    0x14292967,
    0x27b70a85,
    0x2e1b2138,
    0x4d2c6dfc,
    0x53380d13,
    0x650a7354,
    0x766a0abb,
    0x81c2c92e.toInt(),
    0x92722c85.toInt(),
    0xa2bfe8a1.toInt(),
    0xa81a664b.toInt(),
    0xc24b8b70.toInt(),
    0xc76c51a3.toInt(),
    0xd192e819.toInt(),
    0xd6990624.toInt(),
    0xf40e3585.toInt(),
    0x106aa070,
    0x19a4c116,
    0x1e376c08,
    0x2748774c,
    0x34b0bcb5,
    0x391c0cb3,
    0x4ed8aa4a,
    0x5b9cca4f,
    0x682e6ff3,
    0x748f82ee,
    0x78a5636f,
    0x84c87814.toInt(),
    0x8cc70208.toInt(),
    0x90befffa.toInt(),
    0xa4506ceb.toInt(),
    0xbef9a3f7.toInt(),
    0xc67178f2.toInt(),
)
