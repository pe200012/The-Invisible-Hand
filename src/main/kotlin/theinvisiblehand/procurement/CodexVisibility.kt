package theinvisiblehand.procurement

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.SpecialItemSpecAPI
import com.fs.starfarer.api.combat.ShipHullSpecAPI
import com.fs.starfarer.api.impl.SharedUnlockData
import com.fs.starfarer.api.impl.codex.CodexDataV2
import com.fs.starfarer.api.loading.FighterWingSpecAPI
import com.fs.starfarer.api.loading.HullModSpecAPI
import com.fs.starfarer.api.loading.WeaponSpecAPI

/**
 * Guards static rare-item wish catalogs against revealing Codex-locked ships, weapons, fighters,
 * hullmods or special items that the player has not discovered yet.
 */
object CodexVisibility {
    private const val TAG_INVISIBLE_IN_CODEX = "invisible_in_codex"

    /** Pure visibility decision shared with unit tests. */
    internal fun isEntryAllowed(codexLocked: Boolean, hiddenInCodex: Boolean, playerKnows: Boolean): Boolean =
        (!hiddenInCodex && !codexLocked) || playerKnows

    fun canListShip(hull: ShipHullSpecAPI): Boolean {
        val baseId = hull.baseHullId ?: return false
        val hidden = ShipHullSpecAPI.ShipTypeHints.HIDE_IN_CODEX in hull.hints || hull.hasTag(TAG_INVISIBLE_IN_CODEX)
        val knows = runCatching { Global.getSector()?.playerFaction?.knowsShip(baseId) == true }.getOrDefault(false)
        val locked = isLockedSafe { CodexDataV2.getShipEntryId(baseId) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = knows)
    }

    fun canListWeapon(weapon: WeaponSpecAPI): Boolean {
        val id = weapon.weaponId ?: return false
        val hidden = weapon.hasTag(TAG_INVISIBLE_IN_CODEX)
        val knows = runCatching { Global.getSector()?.playerFaction?.knowsWeapon(id) == true }.getOrDefault(false)
        val locked = isLockedSafe { CodexDataV2.getWeaponEntryId(id) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = knows)
    }

    fun canListFighter(wing: FighterWingSpecAPI): Boolean {
        val id = wing.id ?: return false
        val hidden = wing.hasTag(TAG_INVISIBLE_IN_CODEX)
        val knows = runCatching { Global.getSector()?.playerFaction?.knowsFighter(id) == true }.getOrDefault(false)
        val locked = isLockedSafe { CodexDataV2.getFighterEntryId(id) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = knows)
    }

    fun canListHullMod(mod: HullModSpecAPI): Boolean {
        val id = mod.id ?: return false
        val hidden = mod.isHidden || mod.isHiddenEverywhere || mod.hasTag(TAG_INVISIBLE_IN_CODEX)
        val knows = runCatching { Global.getSector()?.playerFaction?.knowsHullMod(id) == true }.getOrDefault(false)
        val locked = isLockedSafe { CodexDataV2.getHullmodEntryId(id) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = knows)
    }

    fun canListSpecialItem(spec: SpecialItemSpecAPI): Boolean {
        val id = spec.id ?: return false
        val hidden = spec.hasTag(TAG_INVISIBLE_IN_CODEX)
        val aware = runCatching { SharedUnlockData.get().isPlayerAwareOfSpecialItem(id) }.getOrDefault(false)
        val locked = isLockedSafe { CodexDataV2.getItemEntryId(id) }
        return isEntryAllowed(codexLocked = locked, hiddenInCodex = hidden, playerKnows = aware)
    }

    private inline fun isLockedSafe(entryId: () -> String?): Boolean = runCatching {
        val id = entryId() ?: return false
        SharedUnlockData.get().isEntryLocked(id)
    }.getOrDefault(false)
}
