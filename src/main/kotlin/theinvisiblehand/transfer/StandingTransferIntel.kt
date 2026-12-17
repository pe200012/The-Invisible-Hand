package theinvisiblehand.transfer

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.SectorEntityToken
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin
import com.fs.starfarer.api.impl.campaign.ids.Factions
import com.fs.starfarer.api.impl.campaign.ids.Tags
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin
import com.fs.starfarer.api.ui.IntelUIAPI
import com.fs.starfarer.api.ui.SectorMapAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.util.Misc
import theinvisiblehand.core.transfer.StandingTransfer
import theinvisiblehand.game.Fleets
import theinvisiblehand.game.IntelEnding
import theinvisiblehand.game.Markets
import theinvisiblehand.text.Text
import java.awt.Color

/**
 * Intel entry for one standing transfer: what it moves on what schedule, what it does now, its totals, and
 * Run now, Pause, Resume, Call off and Delete. Saved by the intel manager: never rename or move this class.
 */
class StandingTransferIntel(val standingId: String, private val fleetName: String) : BaseIntelPlugin() {

    /** The title it had, kept for the few days the entry shows after the player deleted it. */
    private var endedTitle: String? = null

    private val standing: StandingTransfer? get() = TransferManager.get().standing(standingId)

    override fun getName(): String {
        val s = standing ?: return Text.format("xfer.standing.titleEnded", endedTitle ?: "")
        return StandingText.title(s)
    }

    override fun getIcon(): String = TransferManager.ICON

    override fun getFactionForUIColors() = Global.getSector().playerFaction

    override fun getIntelTags(map: SectorMapAPI?): MutableSet<String> {
        val tags = super.getIntelTags(map)
        tags += Tags.INTEL_TRADE
        tags += Factions.PLAYER
        return tags
    }

    override fun addBulletPoints(info: TooltipMakerAPI, mode: IntelInfoPlugin.ListInfoMode, isUpdate: Boolean, tc: Color, initPad: Float) {
        val s = standing ?: return
        info.addPara(StandingText.status(s), tc, initPad)
    }

    override fun createSmallDescription(info: TooltipMakerAPI, width: Float, height: Float) {
        val s = standing
        if (s == null) {
            info.addPara(Text.get("xfer.standing.deletedDesc"), 0f)
            return
        }
        val opad = 10f
        info.addPara(StandingText.status(s), if (s.paused) Misc.getNegativeHighlightColor() else Misc.getHighlightColor(), 0f)
        StandingText.describe(info, s, fleetName, opad)
        val manager = TransferManager.get()
        val running = manager.order(s.runOrderId) != null
        // The buttons keep their places; one that does nothing now is greyed out.
        addGenericButton(info, width, Text.get("xfer.standing.button.runNow"), BUTTON_RUN).isEnabled = !running && manager.standingHasWork(s)
        if (s.paused) {
            addGenericButton(info, width, Text.get("xfer.standing.button.resume"), BUTTON_RESUME)
        } else {
            addGenericButton(info, width, Text.get("xfer.standing.button.pause"), BUTTON_PAUSE)
        }
        addGenericButton(info, width, Text.get("xfer.standing.button.callOff"), BUTTON_CALL_OFF).isEnabled = running
        addGenericButton(info, width, Text.get("xfer.standing.button.delete"), BUTTON_DELETE)
    }

    override fun doesButtonHaveConfirmDialog(buttonId: Any?): Boolean = buttonId == BUTTON_DELETE || buttonId == BUTTON_CALL_OFF

    override fun createConfirmationPrompt(buttonId: Any?, prompt: TooltipMakerAPI) {
        prompt.addPara(Text.get(if (buttonId == BUTTON_DELETE) "xfer.standing.deleteConfirm" else "xfer.standing.callOffConfirm"), 0f)
    }

    override fun buttonPressConfirmed(buttonId: Any?, ui: IntelUIAPI) {
        val manager = TransferManager.get()
        when (buttonId) {
            BUTTON_RUN -> manager.runStandingNow(standingId)
            BUTTON_PAUSE -> manager.setStandingPaused(standingId, true)
            BUTTON_RESUME -> manager.setStandingPaused(standingId, false)
            BUTTON_CALL_OFF -> manager.callOffStandingRun(standingId)
            BUTTON_DELETE -> manager.deleteStanding(standingId)
            else -> return super.buttonPressConfirmed(buttonId, ui)
        }
        ui.updateUIForItem(this)
    }

    override fun getMapLocation(map: SectorMapAPI?): SectorEntityToken? {
        val s = standing ?: return null
        Fleets.byId(s.fleetId)?.takeIf { s.runOrderId != null }?.let { return it }
        return Markets.byId(s.destinationMarketId ?: s.sources.firstOrNull())?.primaryEntity
    }

    override fun getCommMessageSound(): String? = null

    private fun ended(title: String) {
        endedTitle = title
        IntelEnding.afterDelay(this)
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val BUTTON_RUN = "tih_standing_run"
        private const val BUTTON_PAUSE = "tih_standing_pause"
        private const val BUTTON_RESUME = "tih_standing_resume"
        private const val BUTTON_CALL_OFF = "tih_standing_callOff"
        private const val BUTTON_DELETE = "tih_standing_delete"

        fun add(s: StandingTransfer) {
            val name = Fleets.byId(s.fleetId)?.name ?: "?"
            Global.getSector().intelManager.addIntel(StandingTransferIntel(s.id, name), true)
        }

        fun of(standingId: String): StandingTransferIntel? = Global.getSector().intelManager.getIntel(StandingTransferIntel::class.java)
            .firstOrNull { (it as StandingTransferIntel).standingId == standingId } as? StandingTransferIntel

        /** The standing transfer is gone; [title] names it while the entry fades out. */
        fun end(standingId: String, title: String) {
            of(standingId)?.ended(title)
        }
    }
}
