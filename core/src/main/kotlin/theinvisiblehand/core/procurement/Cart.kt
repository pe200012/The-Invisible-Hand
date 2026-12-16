package theinvisiblehand.core.procurement

/** What the player picked in the procurement window: units of each line, in the order picked. Not saved. */
class Cart(units: Map<String, Int> = emptyMap()) {
    private val units = LinkedHashMap(units.filterValues { it > 0 })

    fun quantity(lineId: String): Int = units[lineId] ?: 0

    fun lines(): List<Pair<String, Int>> = units.entries.map { it.key to it.value }

    fun isEmpty(): Boolean = units.isEmpty()

    /** Sets the units of [lineId] to [quantity], at most [max]; zero or less takes the line out. */
    fun set(lineId: String, quantity: Int, max: Int) {
        val n = minOf(quantity, max)
        if (n <= 0) units.remove(lineId) else units[lineId] = n
    }

    fun add(lineId: String, quantity: Int, max: Int) = set(lineId, quantity(lineId) + quantity, max)

    fun remove(lineId: String) {
        units.remove(lineId)
    }

    fun copy(): Cart = Cart(units)
}
