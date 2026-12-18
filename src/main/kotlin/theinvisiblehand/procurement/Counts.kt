package theinvisiblehand.procurement

import com.fs.starfarer.api.util.Misc
import theinvisiblehand.text.Text

/** Numbers with their noun, singular for one: `proc.n.<noun>.one` and `proc.n.<noun>` in the string tables. */
internal object Counts {
    fun units(n: Int, noun: String = "units") = of(noun, n)

    fun ships(n: Int) = of("ships", n)

    fun markets(n: Int) = of("markets", n)

    fun dMods(n: Int) = of("dmods", n)

    fun kinds(n: Int) = of("kinds", n)

    fun storages(n: Int) = of("storages", n)

    /** Travel days, never under one: a trip within reach still takes a day of game time to show up. */
    fun days(days: Float): String {
        val shown = Text.days(maxOf(days, 1f))
        return Text.format(if (shown == "1") "proc.n.days.one" else "proc.n.days", shown)
    }

    private fun of(noun: String, n: Int): String =
        Text.format(if (n == 1) "proc.n.$noun.one" else "proc.n.$noun", Misc.getWithDGS(n.toFloat()))
}
