package theinvisiblehand.transfer

import com.fs.starfarer.api.fleet.FleetMemberAPI
import theinvisiblehand.game.Economy
import theinvisiblehand.text.Text

internal object TransferText {
    fun stockpileTip(vanillaKey: String): String =
        Text.get(if (Economy.usesLtv) "xfer.dialog.option.toStockpileTipLtv" else vanillaKey)

    /** A stored ship by its name and hull, as transfers list it. */
    fun shipLabel(member: FleetMemberAPI): String = Text.format("xfer.dialog.shipLabel", member.shipName, member.hullSpec.hullNameWithDashClass)
}
