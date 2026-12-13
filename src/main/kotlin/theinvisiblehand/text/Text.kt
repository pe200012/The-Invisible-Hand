package theinvisiblehand.text

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.TextPanelAPI
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel
import com.fs.starfarer.api.ui.LabelAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import java.awt.Color
import java.util.IllegalFormatException

/**
 * Player-facing text from `data/strings/strings.json`, category `tih`.
 *
 * Templates use `%1$s`-style placeholders so translations can reorder arguments. Arguments are
 * highlighted when shown through [para] or [line].
 */
object Text {
    private const val CATEGORY = "tih"
    private val log = Global.getLogger(Text::class.java)

    fun get(key: String): String = try {
        Global.getSettings().getString(CATEGORY, key)
    } catch (e: RuntimeException) {
        log.error("Missing string $CATEGORY.$key")
        key
    }

    fun format(key: String, vararg args: Any): String {
        val template = get(key)
        return try {
            String.format(template, *args)
        } catch (e: IllegalFormatException) {
            log.error("Bad placeholders in $CATEGORY.$key: $template", e)
            template
        }
    }

    /** Adds a paragraph with every argument highlighted in [highlight]. */
    fun para(
        tooltip: TooltipMakerAPI,
        pad: Float,
        key: String,
        vararg args: Any,
        color: Color = Misc.getTextColor(),
        highlight: Color = Misc.getHighlightColor(),
    ): LabelAPI = tooltip.addPara(escape(format(key, *args)), pad, color, highlight, *args.map(Any::toString).toTypedArray())

    /** Adds a paragraph whose arguments each get their own colour. */
    fun para(tooltip: TooltipMakerAPI, pad: Float, key: String, args: List<Pair<Any, Color>>): LabelAPI {
        val text = escape(format(key, *args.map { it.first }.toTypedArray()))
        return tooltip.addPara(text, pad, args.map { it.second }.toTypedArray(), *args.map { it.first.toString() }.toTypedArray())
    }

    /** Adds a paragraph to a dialog's text panel with every argument highlighted. */
    fun para(panel: TextPanelAPI, key: String, vararg args: Any, highlight: Color = Misc.getHighlightColor()): LabelAPI =
        panel.addPara(escape(format(key, *args)), Misc.getTextColor(), highlight, *args.map(Any::toString).toTypedArray())

    /** Adds a paragraph to a dialog's text panel whose arguments each get their own colour. */
    fun para(panel: TextPanelAPI, key: String, args: List<Pair<Any, Color>>): LabelAPI {
        val text = escape(format(key, *args.map { it.first }.toTypedArray()))
        val label = panel.addPara(text, Misc.getTextColor(), Misc.getHighlightColor(), *args.map { it.first.toString() }.toTypedArray())
        label.setHighlightColors(*args.map { it.second }.toTypedArray())
        return label
    }

    /** Adds a bulleted line to a notification; arguments are highlighted with their colours. */
    fun line(intel: MessageIntel, key: String, args: List<Pair<Any, Color>>) {
        val text = escape(format(key, *args.map { it.first }.toTypedArray()))
        intel.addLine(
            com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin.BULLET + text,
            Misc.getTextColor(),
            args.map { it.first.toString() }.toTypedArray(),
            *args.map { it.second }.toTypedArray(),
        )
    }

    fun credits(amount: Float): String = Misc.getDGSCredits(amount)

    fun days(days: Float): String = Misc.getRoundedValueMaxOneAfterDecimal(days)

    fun commodityName(commodityId: String): String =
        Global.getSector()?.economy?.getCommoditySpec(commodityId)?.name ?: commodityId

    /** Shows a short notification in the campaign message area; clicking opens [target] in the intel screen. */
    fun notify(intel: MessageIntel, target: IntelInfoPlugin?) {
        val ui = Global.getSector().campaignUI
        if (target != null) {
            ui.addMessage(intel, com.fs.starfarer.api.campaign.comm.CommMessageAPI.MessageClickAction.INTEL_TAB, target)
        } else {
            ui.addMessage(intel)
        }
    }

    /** The game's `addPara` runs `String.format` again; protect literal percent signs. */
    private fun escape(text: String): String = text.replace("%", "%%")
}
