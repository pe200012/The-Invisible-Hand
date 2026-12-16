package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.ids.Factions
import java.io.Serializable

/**
 * Ships a task group bought and tows, outside its fleet so Nexerelin neither charges their upkeep nor
 * counts them as part of the group. They belong to the player and must survive saving, so this is the
 * one saved class of the mod that holds game objects. Saved: never rename or move this class.
 */
class TowedShips private constructor() : Serializable {

    /** Per order, a cargo whose mothballed ships are the towed ones, as a storage holds ships. */
    private var holds: HashMap<String, CargoAPI> = HashMap()

    fun ships(orderId: String): List<FleetMemberAPI> = holds[orderId]?.mothballedShips?.membersListCopy.orEmpty()

    fun ship(orderId: String, memberId: String): FleetMemberAPI? = ships(orderId).firstOrNull { it.id == memberId }

    fun add(orderId: String, member: FleetMemberAPI) {
        val hold = holds.getOrPut(orderId) {
            Global.getFactory().createCargo(true).apply { initMothballedShips(Factions.PLAYER) }
        }
        hold.mothballedShips.addFleetMember(member)
    }

    /** Takes [member] out of the tow; returns false when it was not towed for [orderId]. */
    fun remove(orderId: String, member: FleetMemberAPI): Boolean {
        val fleet = holds[orderId]?.mothballedShips ?: return false
        if (member !in fleet.membersListCopy) return false
        fleet.removeFleetMember(member)
        if (fleet.membersListCopy.isEmpty()) holds.remove(orderId)
        return true
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (holds == null) holds = HashMap()
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val PERSIST_KEY = "tih_towed_ships"

        fun get(): TowedShips {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? TowedShips ?: TowedShips().also { data[PERSIST_KEY] = it }
        }
    }
}
