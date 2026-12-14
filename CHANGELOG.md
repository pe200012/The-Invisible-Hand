# Changelog

## v2.1.0

### Added
- **Idle location for auto-trading task groups**: pick a market where the group waits while it finds no profitable trade, and after you stop auto-trading. A group with an idle location does not relocate on its own.

### Changed
- **Auto-trade settles with your monthly income.** Trades no longer change your credits as they happen.
  - In the income report, each task group's entry gets an "Auto-trade" line beside the upkeep Nexerelin charges, so the entry's net shows whether trading pays for the group. A purchase is deducted only when its cargo sells, so the line holds profits and losses; hovering over it shows the sales and what the cargo sold had cost. The group's intel entry shows this month's result so far.
  - Cargo still aboard when you stop a group or give it other orders, and cargo that is lost, is charged at its purchase price. Cargo left aboard sells when the group trades again.
  - The credit cap counts this month's trade results and subtracts any debt from last month.
  - Cargo bought before updating sells straight into your credits, as before.
  - A sale notice gives the price and the profit, added to this month's income. A purchase notice says the cost is charged when the cargo sells or is lost.
- **More trades go ahead.**
  - A task group buys the amount of each commodity that earns most instead of as much as fits. Each unit bought costs more than the last and each unit sold fetches less, so a full hold often came out at a loss and the trade was dropped.
  - Supplies no longer count as a trip cost: Nexerelin charges a group's maintenance every month whether it trades or not. The fuel it charges per light-year still counts.
- **Mixed cargo.** A task group fills the room its best commodity leaves with other commodities bound for the same market, fuel in its tanks included. Buying or selling several commodities at once makes one notice; the group's intel entry lists each commodity.
- A task group that finds no profitable trade says so once, and again only after it has traded since, instead of every five days. The notice no longer lists minimum profit, credits and budget. The periodic auto-trade report still lists idle groups.
- **Loot Dispatch builds a cargo cache** instead of calling freighters to your side. Choose a carrier, the cargo and a destination; the cargo is sealed into a cache and you can fly on. The carrier flies out to the cache, then sells the cargo or takes it to your storage.
  - A cache goes next to an uncolonized planet without a decivilized population, or next to an asteroid, and only while no other fleet has you on its sensors. It cannot be built in hyperspace.
  - Building it uses 20 heavy machinery and 20 supplies, plus 10 heavy machinery and 20 metals for every 100 units of cargo begun.
  - Salvagers empty a cache no carrier collected after 120 days. You are warned 30 days before.
  - The ability charges for a moment, slowing your fleet, and sends out a pulse before the dispatch opens. It is greyed out, like any other ability, wherever a cache cannot be built; its tooltip lists every rule and what stops it where you are. Your quartermaster, the same officer for the whole game, presents dispatches.
  - The dispatch menu shows the carrier, cargo and destination you chose on its options. Destinations come from one submenu: the most profitable market and the nearest storage, named with their figures, or any market or storage on the map. Hovering over Confirm shows the whole order (arrival, trip cost, commission, net, cache materials) and anything that still stops it.
  - **Hired courier**: comes from the market nearest the cache. You pay up front for the fuel and supplies of the whole trip. On a sale it keeps 15% of the proceeds; taking cargo to storage costs freight by amount and distance instead.
  - **Your own task groups** carry for free, then go back to auto-trading or to the order they had before.
  - A carrier takes only what fits in its holds. The next dispatch can be booked 7 days later.
  - If the market falls through, the carrier sells elsewhere. Cargo that does not sell, and AI cores in a sale, go to your nearest storage; without one, the carrier drops them where it is for you to collect. Dropped cargo is found by salvagers like a cache.
  - Click a cache or dropped cargo to see what it holds, take it back, or call a carrier when none is coming.
  - Each dispatch has an intel entry that shows where the cargo is and, once the dispatch is over, what was sold, stored, taken back or lost, and what the courier was paid. Its "Change orders" button picks another destination from the same submenu, for a sale or for storage, or cancels the dispatch. A courier charges up front when the new trip costs more than the rest of the old one. When you cancel, a carrier that already has the cargo aboard drops it where it is; in hyperspace, once it reaches the star system it was heading for. When no carrier is coming, you can call one from the intel entry too.
  - Take some or all of the cargo back from the carrier: intercept a hired courier, or open a comm link with your task group and choose "Loot Dispatch orders". Both also offer the intel entry's orders.
- New Loot Dispatch settings: cooldown, the cache rules, costs and lifetime, the courier's cut, freight rate and size, and whether auto-trading task groups may carry dispatches.
- "Auto-trade" in a task group's "Give orders" menu opens a submenu: start now, start from a market, stop, and the idle location.

Dispatches underway in a v2.0.0 save: freighters already carrying cargo finish their trip, and unsold cargo goes to your storage instead of back to you. Freighters still waiting for orders leave.

### Removed
- The "Idle Notification Interval" setting, which the once-only idle notice replaces.
- Task groups no longer buy supplies and fuel for themselves, and the five resupply settings are gone. Nexerelin already charges a group's supplies and fuel with its monthly upkeep, and the group uses none from its holds. Supplies in their holds are sold with the leftover cargo.

### Fixed
- The recent trades table in an auto-trading task group's intel entry cut quantities, commodity names and routes short. Its columns now fit their contents.
- Intel entries of task groups that stopped auto-trading stayed in the intel list for good. They now leave it three days after trading stops, and entries already stuck in a save leave three days after loading it.
- The average profit per day in an auto-trading task group's intel entry divided the last 30 days' sales by the days since the first of them, so a group with few recent sales showed several times its real rate. It now covers the last 90 days, or the days since the group started trading if fewer.
- tih_config.json said LunaLib settings open with F2, which opens the Codex in 0.98. LunaLib uses F3, or Shift+F2.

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
