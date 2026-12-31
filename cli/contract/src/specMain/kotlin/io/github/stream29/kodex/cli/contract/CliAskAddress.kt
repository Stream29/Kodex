package io.github.stream29.kodex.cli.contract

/** Canonical `AGENT:LOCAL` question address shared by CLI syntax parsing and presentation. */
public data class CliAskAddress(public val agent: Int, public val local: Long) {
    init {
        require(agent >= 0 && local >= 0)
    }

    override fun toString(): String = "$agent:$local"

    public companion object {
        public fun parse(raw: String): CliAskAddress? {
            val separator = raw.indexOf(':')
            if (separator < 1) return null
            val agent = raw.substring(0, separator).canonicalNumber()?.takeIf { it <= Int.MAX_VALUE }?.toInt()
                ?: return null
            val local = raw.substring(separator + 1).canonicalNumber() ?: return null
            return CliAskAddress(agent, local)
        }

        private fun String.canonicalNumber(): Long? =
            toLongOrNull()?.takeIf { it >= 0 && it.toString() == this }
    }
}
