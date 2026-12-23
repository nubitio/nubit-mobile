package io.nubit.mobile.core

/**
 * An amount in céntimos. Money never goes through Double: the API sends decimals as text and [parse] reads them
 * digit by digit.
 */
public data class Money(val cents: Long) : Comparable<Money> {
    public operator fun plus(other: Money): Money = Money(cents + other.cents)

    public operator fun minus(other: Money): Money = Money(cents - other.cents)

    public operator fun times(quantity: Int): Money = Money(cents * quantity)

    override fun compareTo(other: Money): Int = cents.compareTo(other.cents)

    /** As the API takes it: "2690.00". */
    public fun toDecimal(): String = render(separator = "")

    /** As Peruvian tills write it: "S/ 2,690.00". */
    public fun format(symbol: String = "S/"): String = "$symbol ${render(separator = ",")}"

    override fun toString(): String = toDecimal()

    private fun render(separator: String): String {
        val digits = cents.toString().removePrefix("-").padStart(3, '0')
        val whole = digits.dropLast(2).reversed().chunked(3).joinToString(separator).reversed()
        return (if (cents < 0) "-" else "") + whole + "." + digits.takeLast(2)
    }

    public companion object {
        public val Zero: Money = Money(0)
        private val decimal = Regex("""(-?)(\d{1,15})(?:\.(\d+))?""")

        /** Reads "2690", "2690.5" or "2690.005" (half away from zero); null for anything else. */
        public fun parse(text: String): Money? {
            val (sign, whole, fraction) = decimal.matchEntire(text.trim())?.destructured ?: return null
            val padded = fraction.padEnd(3, '0')
            val cents = whole.toLong() * 100 + padded.take(2).toLong() + if (padded[2] >= '5') 1 else 0
            return Money(if (sign == "-") -cents else cents)
        }
    }
}
