package theinvisiblehand.dispatch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.characters.PersonAPI
import com.fs.starfarer.api.impl.campaign.ids.Ranks

/** The quartermaster who presents loot dispatches: one per save, created on first use. */
object DispatchOfficer {
    private const val PERSIST_KEY = "tih_dispatch_officer"
    private const val PIRATE_PORTRAIT = "portrait_pirate"

    fun get(): PersonAPI {
        val data = Global.getSector().persistentData
        (data[PERSIST_KEY] as? PersonAPI)?.let { return it }
        return create().also { data[PERSIST_KEY] = it }
    }

    /** Shows the quartermaster beside [dialog]'s text, without the relationship bar meant for strangers. */
    fun show(dialog: InteractionDialogAPI) = dialog.visualPanel.showPersonInfo(get(), false, false)

    private fun create(): PersonAPI {
        val sector = Global.getSector()
        val faction = sector.playerFaction
        val person = faction.createRandomPerson()
        // The player faction offers every portrait of character creation: pirates too, and the player's own.
        val own = sector.playerPerson?.portraitSprite
        faction.getPortraits(person.gender).items
            .filter { !it.contains(PIRATE_PORTRAIT) && it != own }
            .randomOrNull()
            ?.let { person.portraitSprite = it }
        person.rankId = Ranks.SPACE_LIEUTENANT
        person.postId = Ranks.POST_SUPPLY_OFFICER
        return person
    }
}
