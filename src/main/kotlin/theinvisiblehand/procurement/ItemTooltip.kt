package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CargoStackAPI
import com.fs.starfarer.api.loading.Description
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI.TooltipCreator
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.text.Text

/**
 * The hover card of an item row. The game's cargo icons show no card inside a custom dialog, so weapons,
 * wings and commodities get one built from their specs; special items, modspecs included, draw the game's
 * own through their plugin.
 */
class ItemTooltip(private val stack: CargoStackAPI) : TooltipCreator {

    override fun isTooltipExpandable(tooltipParam: Any?): Boolean = false

    override fun getTooltipWidth(tooltipParam: Any?): Float = WIDTH

    override fun createTooltip(tooltip: TooltipMakerAPI, expanded: Boolean, tooltipParam: Any?) {
        val pad = 3f
        val opad = 10f
        val special = stack.plugin
        if (stack.isSpecialStack && special != null) {
            // Some mods' items expect the cargo screen behind their card; ours falls back to name and text.
            try {
                special.createTooltip(tooltip, false, null, null)
                return
            } catch (e: RuntimeException) {
                log.warn("Item card of ${stack.specialDataIfSpecial?.id} failed", e)
            }
            tooltip.addTitle(stack.displayName)
            stack.specialItemSpecIfSpecial?.desc?.takeIf { it.isNotBlank() }?.let { tooltip.addPara(literal(it), Misc.getGrayColor(), opad) }
            return
        }
        tooltip.addTitle(stack.displayName)
        val weapon = stack.weaponSpecIfWeapon
        val wing = stack.fighterWingSpecIfWing
        when {
            weapon != null -> {
                val mount = Text.format("proc.item.mount", Text.get("proc.weaponSize.${weapon.size.name}"), Text.get("proc.weaponType.${weapon.mountType.name}"))
                val role = weapon.primaryRoleStr?.takeIf { it.isNotBlank() }
                tooltip.addPara(literal(listOfNotNull(mount, role).joinToString(" · ")), Misc.getGrayColor(), pad)
                Text.para(tooltip, opad, "proc.item.op", Math.round(weapon.getOrdnancePointCost(null)))
                Text.para(tooltip, pad, "proc.item.range", Math.round(weapon.maxRange))
                val stats = weapon.derivedStats
                if (stats != null && stats.damagePerShot > 0f) {
                    Text.para(tooltip, pad, "proc.item.damage", Math.round(stats.damagePerShot), Math.round(stats.dps))
                    if (stats.fluxPerSecond > 0f) Text.para(tooltip, pad, "proc.item.flux", Math.round(stats.fluxPerSecond))
                }
                origin(tooltip, weapon.tier, weapon.manufacturer)
                description(tooltip, weapon.weaponId, Description.Type.WEAPON)
            }
            wing != null -> {
                wing.roleDesc?.takeIf { it.isNotBlank() }?.let { tooltip.addPara(literal(it), Misc.getGrayColor(), pad) }
                Text.para(tooltip, opad, "proc.item.op", Math.round(wing.getOpCost(null)))
                Text.para(tooltip, pad, "proc.item.fighters", wing.numFighters)
                Text.para(tooltip, pad, "proc.item.range", Math.round(wing.range))
                val hull = wing.variant?.hullSpec
                origin(tooltip, wing.tier, hull?.manufacturer)
                if (hull != null) description(tooltip, hull.hullId, Description.Type.SHIP)
            }
            stack.isCommodityStack -> description(tooltip, stack.commodityId, Description.Type.RESOURCE)
        }
    }

    private fun origin(tooltip: TooltipMakerAPI, tier: Int, manufacturer: String?) {
        val maker = manufacturer?.takeIf { it.isNotBlank() }
        if (maker != null) Text.para(tooltip, 3f, "proc.item.origin", tier, maker) else Text.para(tooltip, 3f, "proc.item.tier", tier)
    }

    private fun description(tooltip: TooltipMakerAPI, id: String?, type: Description.Type) {
        val text = id?.let { runCatching { Global.getSettings().getDescription(it, type) }.getOrNull() }?.text1
        if (!text.isNullOrBlank()) tooltip.addPara(literal(text), Misc.getGrayColor(), 10f)
    }

    /** The game formats paragraph text; a percent sign in a description would break it. */
    private fun literal(text: String): String = text.replace("%", "%%")

    companion object {
        private const val WIDTH = 400f
        private val log = Global.getLogger(ItemTooltip::class.java)

        /** The image that stands for the goods of [stack], loaded if need be; null when it has none. */
        fun spriteOf(stack: CargoStackAPI): String? {
            val path = when {
                stack.isWeaponStack -> stack.weaponSpecIfWeapon?.let { it.turretSpriteName?.takeIf(String::isNotBlank) ?: it.hardpointSpriteName }
                stack.isFighterWingStack -> stack.fighterWingSpecIfWing?.variant?.hullSpec?.spriteName
                stack.isSpecialStack -> stack.hullModSpecIfHullMod?.spriteName ?: stack.specialItemSpecIfSpecial?.iconName
                stack.isCommodityStack -> stack.resourceIfResource?.iconName
                else -> null
            }?.takeIf { it.isNotBlank() } ?: return null
            return try {
                Global.getSettings().loadTexture(path)
                path
            } catch (e: Exception) {
                log.warn("No image at $path", e)
                null
            }
        }
    }
}
