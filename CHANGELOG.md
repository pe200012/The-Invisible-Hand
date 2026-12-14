# Changelog

## v2.0.1

### Changed
- **Trade fleets now pay tariffs**, as you do at the open market. Their prices used to leave the tariff out, so they traded tariff-free; with tariffs, far fewer routes pay off. Turn off "Pay Tariffs" to trade tariff-free as before.

### Fixed
- Fuel was never traded, although "Trade Fuel" was on.
- Loot Dispatch sold commodities without paying the tariff; weapons and fighters already paid it.
- LunaLib showed no author and no icon for the mod.

## v2.0.0
Rewrite of the whole mod. Saves from v0.1.0 to v1.0.2 load as they are; fleets that were auto-trading keep trading, and their trade history carries over.

### Added
- **Loot Dispatch** ability: call a freighter group and hand it the cargo you choose.
  - **Sell**: pick a market, or let it pick the most profitable one. It sells there, sends you the credits and brings back anything it could not sell. AI cores and special items are never sold; the protected list is configurable.
  - **Store**: it hauls the cargo, AI cores and special items included, to one of your storages (your colonies, or markets where you rent storage).
  - You pay the fuel and supplies for the trip when it leaves.
- **Auto-trade, starting from a market...**: the task group flies to a market you pick, then starts trading. Useful for groups far from the core worlds.
- **Idle relocation**: a fleet that finds no route for 10 days moves to the busiest nearby group of markets and tries again.
- **Notification toggles** for purchases, sales, offloading, idling, relocation and loot dispatch. Purchase notifications are off by default, except each fleet's first purchase after auto-trade starts, which confirms the fleet is working.
- **Weekly report**: one message covering all trade fleets: trades and profit, the best fleet, fleets idling without a route, and fleets far behind schedule on their current trip, which are probably stuck. The interval is configurable; 0 turns it off.
- **Fuel trading** within the fleet's free fuel tank space.
- Commodity and market blacklists in the settings.
- Chinese translation, available as a separate download.
- More fleet details in the intel entry: location, cargo and fuel capacity, burn level.

### Fixed
- **Fleets only traded between a market with excess and a market with a shortage**, so in a stable sector they found almost nothing to do. They now also trade on plain price differences, as long as the source has the goods and the destination uses them. Because the game only updates prices every few days, a price trade needs a 10 percent safety margin, and a market side that a fleet is trading or traded in the last 3 days is not price-traded again until its prices have caught up. The old behaviour is available as "Trade only imbalances". Thanks to IceFire for spotting this.
- Fleets no longer try to trade goods that are illegal at a market; its open market does not deal in them.
- The minimum profit per day setting had no effect; routes always used 100 credits per day.
- A fleet carrying cargo that could only be sold at a loss could keep changing its destination. It now picks the smallest loss, and only takes a detour when it is clearly better.
- The intel entry disappeared unless it was marked important.
- Stopping auto-trade left the task group waiting 99999 days at an unknown destination; it now orbits the nearest market.
- Offloading sold the fleet's crew and marines.
- Fleets could wait forever for the shared trade budget; planning now only picks routes that fit the budget left by other fleets.

### Changed
- LunaLib settings are grouped into General, Notifications, Loot Dispatch and Advanced tabs. Values saved in v1 are kept.
- `multiFleetReservationExpiryDays` and the unused `impactPenalty` settings are removed.

## v1.0.2
### Fixed
- Fixed crash when stopping auto-trade on saves upgraded to v1.0.1
  - Reset transient planning queue state on game load to discard stale or incompatible saved queue data
  - Prevents `PlanningBudgetQueue.remove()` null crash during cleanup/stop-auto-trade flow

## v1.0.1
### Fixed
- Fixed bug where multiple auto-trading fleets would get stuck "waiting for global budget"
  - Replaced ad-hoc queue management with dedicated `PlanningBudgetQueue` class
  - Fleets now leave planning queue immediately after successful reservation instead of remaining at queue head
  - Budget exhaustion now rotates queue head to next waiting fleet instead of blocking indefinitely
  - Added regression tests

## v1.0.0
### Added
- Optional LunaLib integration: in-game configuration UI with live updates
- Version Checker metadata (`.version` + `version_files.csv`) for update notifications
- Credit usage cap: limit the percent of player credits/exposure used for auto-trading
- Multi-hop trade planning (beam search lookahead) with uncertainty discount for long travel legs
- Automatic adaptation: mid-travel revalidation, replanning, and salvage reroute when a sale would be a large loss
- Multi-fleet coordination:
  - Market-flow reservations (excess/deficit) to reduce route collisions between trade fleets
  - Global trading budget/exposure cap across fleets
  - Fair round-robin budget queue to prevent starvation
  - Global planning throttle to avoid CPU spikes when many fleets replan
- Plan persistence: saves `currentPlan` + `planIndex` to fleet memory and restores after save/load

### Changed
- Route selection now primarily follows real market flow (excess at source, deficit at destination) and planning-time reservations
- Route search performance tuned: bounded top-K sources/destinations per commodity + cached travel-time/distance lookups
- Trade notifications formatting improved for readability

### Fixed
- Trade impact application aligned with vanilla/Nex-style semantics (correct sign + caps by excess/deficit)
- Consistent quantity cap scaling across route search paths (config-driven)

### Deprecated
- Route impact-penalty settings are no longer used for route selection (kept only for backward config compatibility)

---

## v0.1.0
### Added
- Initial release: auto-trading for Nexerelin Special Task Groups / detachments
- Single-leg route evaluation with greedy chaining after each sale
- JSON configuration (`data/config/tih_config.json`) for tuning route scoring and behavior
- Auto-resupply and cargo offload handling
- Trade intel/history logging and player notifications

### Notes
- Requires Nexerelin + LazyLib (and Kotlin runtime as shipped/required by the mod setup)
