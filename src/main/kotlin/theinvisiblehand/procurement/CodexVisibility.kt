package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.SpecialItemSpecAPI
import com.fs.starfarer.api.combat.ShipHullSpecAPI
import com.fs.starfarer.api.impl.SharedUnlockData
import com.fs.starfarer.api.impl.campaign.ids.Tags
import com.fs.starfarer.api.impl.codex.CodexDataV2
import com.fs.starfarer.api.loading.FighterWingSpecAPI
import com.fs.starfarer.api.loading.HullModSpecAPI
import com.fs.starfarer.api.loading.WeaponSpecAPI

/**
 * Guards static rare-item wish catalogs against revealing Codex-locked ships, weapons, fighters,
 * hullmods or special items that the player has not discovered yet.
 */
object CodexVisibility {
    /** Pure visibility decision shared with unit tests. */
    internal fun isEntryAllowed(codexLocked: Boolean, hiddenInCodex: Boolean, playerKnows: Boolean): Boolean =
        (!hiddenInCodex && !codexLocked) || playerKnows

    fun canListShip(hull: ShipHullSpecAPI): Boolean {
        val baseId = hull.baseHullId ?: return false
        val hidden = ShipHullSpecAPI.ShipTypeHints.HIDE_IN_CODEX in hull.hints || hull.hasTag(Tags.INVISIBLE_IN_CODEX)
        val knows = runCatching { Global.getSector()?.playerFaction?.knowsShip(baseId) == true }.getOrDefault(false)
        val locked = isLockedSafe(hull.tags) { CodexDataV2.getShipEntryId(baseId) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = knows)
    }

    fun canListWeapon(weapon: WeaponSpecAPI): Boolean {
        val id = weapon.weaponId ?: return false
        val hidden = weapon.hasTag(Tags.INVISIBLE_IN_CODEX)
        val knows = runCatching { Global.getSector()?.playerFaction?.knowsWeapon(id) == true }.getOrDefault(false)
        val locked = isLockedSafe(weapon.tags) { CodexDataV2.getWeaponEntryId(id) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = knows)
    }

    fun canListFighter(wing: FighterWingSpecAPI): Boolean {
        val id = wing.id ?: return false
        val hidden = wing.hasTag(Tags.INVISIBLE_IN_CODEX)
        val knows = runCatching { Global.getSector()?.playerFaction?.knowsFighter(id) == true }.getOrDefault(false)
        val locked = isLockedSafe(wing.tags) { CodexDataV2.getFighterEntryId(id) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = knows)
    }

    fun canListHullMod(mod: HullModSpecAPI): Boolean {
        val id = mod.id ?: return false
        val hidden = mod.isHidden || mod.isHiddenEverywhere || mod.hasTag(Tags.INVISIBLE_IN_CODEX)
        val knows = runCatching { Global.getSector()?.playerFaction?.knowsHullMod(id) == true }.getOrDefault(false)
        val locked = isLockedSafe(mod.tags) { CodexDataV2.getHullmodEntryId(id) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = knows)
    }

    fun canListSpecialItem(spec: SpecialItemSpecAPI): Boolean {
        val id = spec.id ?: return false
        val hidden = spec.hasTag(Tags.INVISIBLE_IN_CODEX)
        val aware = runCatching { SharedUnlockData.get().isPlayerAwareOfSpecialItem(id) }.getOrDefault(false)
        val locked = isLockedSafe(spec.tags) { CodexDataV2.getItemEntryId(id) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = aware)
    }

    /** An empty Codex map during initialization must not reveal a gated entry. */
    internal fun lockedOrPending(locked: Boolean?, tags: Set<String>?): Boolean =
        locked ?: (tags != null && (Tags.CODEX_UNLOCKABLE in tags || Tags.CODEX_REQUIRE_RELATED in tags))

    private inline fun isLockedSafe(tags: Set<String>?, entryId: () -> String?): Boolean =
        lockedOrPending(runCatching { entryId()?.let { CodexDataV2.getEntry(it)?.isLocked } }.getOrNull(), tags)
}
