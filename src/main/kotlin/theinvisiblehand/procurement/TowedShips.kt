package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.ids.Factions
import theinvisiblehand.core.logistics.TowDisposition
import java.io.Serializable

/**
 * Unique ownership metadata for a towed ship. Saved inside [TowedShips]; never rename or move this class.
 */
class TowRecord(
    val orderId: String,
    val memberId: String,
    val sourceMarketId: String?,
    val carrierEpoch: String?,
    var disposition: TowDisposition = TowDisposition.TOWED,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

/**
 * Ships a task group bought and tows, outside its fleet so Nexerelin neither charges their upkeep nor
 * counts them as part of the group. They belong to the player and must survive saving, so this is the
 * one saved class of the mod that holds game objects. Saved: never rename or move this class.
 */
class TowedShips private constructor() : Serializable {

    /** Per order, a cargo whose mothballed ships are the towed ones, as a storage holds ships. */
    private var holds: HashMap<String, CargoAPI> = HashMap()

    /** Per member id, the unique ownership and disposition record preventing duplicate ownership. */
    private var records: HashMap<String, TowRecord> = HashMap()

    fun ships(orderId: String): List<FleetMemberAPI> = holds[orderId]?.mothballedShips?.membersListCopy.orEmpty()

    fun ship(orderId: String, memberId: String): FleetMemberAPI? = ships(orderId).firstOrNull { it.id == memberId }

    fun record(memberId: String): TowRecord? = records[memberId]

    fun activeOwner(memberId: String): TowRecord? = records[memberId]?.takeIf { it.disposition == TowDisposition.TOWED }

    /** All orders that still hold towed ships (e.g. ships retained in custody when the player fleet was full). */
    fun heldOrderIds(): Set<String> = holds.keys.toSet()

    /**
     * Registers [member] under [orderId]. Refuses when [member.id] already has another active [TowDisposition.TOWED]
     * owner or is already stored under [orderId], preventing ship duplication or split ownership.
     */
    fun add(
        orderId: String,
        member: FleetMemberAPI,
        sourceMarketId: String? = null,
        carrierEpoch: String? = null,
    ): Boolean {
        val existingOwner = activeOwner(member.id)
        if (existingOwner != null && existingOwner.orderId != orderId) {
            log.error("Refused duplicate tow ownership for ship ${member.id}: owned by ${existingOwner.orderId}, requested by $orderId")
            return false
        }
        val hold = holds.getOrPut(orderId) {
            Global.getFactory().createCargo(true).apply { initMothballedShips(Factions.PLAYER) }
        }
        if (hold.mothballedShips.membersListCopy.any { it.id == member.id }) {
            log.warn("Ship ${member.id} is already present in tow hold for $orderId")
            return false
        }
        hold.mothballedShips.addFleetMember(member)
        records[member.id] = TowRecord(orderId, member.id, sourceMarketId, carrierEpoch, TowDisposition.TOWED)
        return true
    }

    /**
     * Takes [member] out of the tow and records its [disposition]. Returns false when it was not owned by [orderId].
     */
    fun remove(
        orderId: String,
        member: FleetMemberAPI,
        disposition: TowDisposition = TowDisposition.STORED,
    ): Boolean {
        val owner = records[member.id]
        if (owner != null && (owner.orderId != orderId || owner.disposition != TowDisposition.TOWED)) {
            log.error("Refused tow removal for ship ${member.id} by $orderId; recorded owner=${owner.orderId} state=${owner.disposition}")
            return false
        }
        val fleet = holds[orderId]?.mothballedShips ?: return false
        val target = fleet.membersListCopy.firstOrNull { it.id == member.id } ?: return false
        fleet.removeFleetMember(target)
        if (fleet.membersListCopy.isEmpty()) holds.remove(orderId)
        if (owner != null) {
            owner.disposition = disposition
        } else {
            records[member.id] = TowRecord(orderId, member.id, null, null, disposition)
        }
        return true
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readResolve(): Any {
        if (holds == null) holds = HashMap()
        if (records == null) records = HashMap()
        // Backfill ownership records for ships saved before TowRecord existed.
        for ((orderId, cargo) in holds) {
            val members = cargo.mothballedShips?.membersListCopy ?: continue
            for (member in members) {
                records.putIfAbsent(member.id, TowRecord(orderId, member.id, null, null, TowDisposition.TOWED))
            }
        }
        return this
    }

    companion object {
        private const val serialVersionUID = 1L
        private const val PERSIST_KEY = "tih_towed_ships"
        private val log = Global.getLogger(TowedShips::class.java)

        /** Pure helper checking unique active ownership across a tow record table. */
        internal fun canClaim(existingOrderId: String?, existingDisposition: TowDisposition?, targetOrderId: String): Boolean =
            existingOrderId == null || existingDisposition != TowDisposition.TOWED || existingOrderId == targetOrderId

        fun get(): TowedShips {
            val data = Global.getSector().persistentData
            return data[PERSIST_KEY] as? TowedShips ?: TowedShips().also { data[PERSIST_KEY] = it }
        }
    }
}
