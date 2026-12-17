package theinvisiblehand.transfer

import com.fs.starfarer.api.fleet.FleetMemberAPI
import theinvisiblehand.text.Text

internal object TransferText {
    /** A stored ship by its name and hull, as transfers list it. */
    fun shipLabel(member: FleetMemberAPI): String = Text.format("xfer.dialog.shipLabel", member.shipName, member.hullSpec.hullNameWithDashClass)
}
