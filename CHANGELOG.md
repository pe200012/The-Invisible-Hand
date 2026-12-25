# Changelog

## v2.3.0

### Added
- **Optional black market trading.**
  - Auto-trade: each task group's intel entry has a "Black markets" toggle (off by default). When on, locally banned goods are bought and sold on the black market while legal goods stay on the open market. Trades count as your own, raise suspicion at that market and affect faction standing at month-end; in Extended Mode, black market bribes apply as usual.
  - Procurement: toggle black markets in the procurement window to include black market ships and goods, and to allow black market replacements when a picked ship is sold before arrival.
- **LTV-Economy support.** When LTV-Economy is enabled, auto-trade, procurement and colony stockpile deliveries read live LTV prices, shelves and holdings directly, and pause ticks while LTV's background economy loop is running.
- **Starsector 0.98.5a and Extended Mode support**, with three `auto / on / off` balance switches in LunaLib and `data/config/tih_config.json` (`auto` enables each rule in Extended Mode only; `on` and `off` override it in any mode):
  - **Rare intel gating and finite wishlists (`procurement.rareIntelGating`).** Rare procurement items (ships, weapons, fighters, hullmods and special items) are served only from channel snapshots recorded when you or your task groups dock at a port, marked stale after `intelFreshDays` (7 days by default). Bulk commodities stay visible everywhere. Add finite-quantity wishes from your cart or from a Codex-filtered static catalog (locked Codex entries are not spoiled) with price caps, black market toggle, and ship min/max D-mod bounds. A shared rotating contact quota checks up to 5 channels every 3 days, spawns sub-orders on matches, and records near misses (black market, D-mod mismatch, or over price cap).
  - **Unshielded fleets and real encounters (`balance.unshieldedFleets`).** Trade and logistics fleets no longer fly with artificial anti-engagement flags. Damaged or low-CR groups retreat to a friendly port to repair while quarantining battle spoils, and destroyed fleets accurately settle cargo and towed-ship losses. Hired couriers bring a configurable combat escort (20 FP by default).
  - **Auto-trade network operating fee (`balance.networkOperatingFee`).** A standalone monthly diminishing-returns fee under `Fleet` in the income report, separate from colony `OUTPOSTS`. In Extended Mode it reads `ext_corruptionThreshold` and `ext_corruptionExponent` (falling back to 200,000 and exponent 2 if forced on outside Extended Mode). The first partial month is a shadow summary only, and a net monthly loss carries forward once to offset the next month.
- **Normal-mode route insurance.** While fleets fly shielded, loaded task-group legs pay route insurance based on cargo value, distance and market risk. Bringing combat escorts cuts up to 65% of the risk portion; mid-trip redirects pay only any positive difference. Never charged when fleets fly unshielded or on hired couriers.
- **Direct face-to-face handover to a task group.** "Hand over cargo..." in `Logistics & trade` transfers cargo straight from your fleet into a nearby task group to sell or store, with no cache materials, site restrictions, sensor checks or ability cooldown.
- **Comm-relay delays and remote handover windows.**
  - Outside comm relay range, new orders, redirects and cancellations queue by distance and transmit as soon as relay coverage returns. Loot Dispatch caches can be sealed offline and launch once the queued dispatch transmits.
  - Delivering procurement or transfer cargo to your fleet outside the local system charges a handover fee, locks your confirmed rendezvous system and sets pursuit and follow deadlines (7 days follow in normal mode, 3 days in Extended Mode, shown in intel). If a deadline expires, the group flies the cargo back to storage. You can pay the fee delta from intel to move the rendezvous to your current location. In Extended Mode, remote fuel handovers also reserve outbound, return and safety fuel.
- **Multi-stop milk-run transfers and procurement polish.**
  - Standing transfers can collect across several storages in one trip and use a reorder ratio threshold so small dips do not launch constant runs.
  - Added a "Hide known hullmods" toggle (off by default) to the procurement window and static wish picker.
  - Auto-trade intel entries now show why an idle fleet found no route, plus estimated monthly upkeep and net income; dispatch previews show the opportunity cost of borrowing an auto-trading group.

### Changed
- **Auto-trade buys with your credits up front, and pays profits monthly.**
  - Purchases deduct cargo cost from your credits right away and return the cost (up to actual sale revenue) on sale. Profits still book to each task group's "Auto-trade" line in the monthly income report on the 1st; losses are already covered at purchase and are not charged twice at month-end. Legacy cargo bought before updating settles under the old on-account rules.
  - Auto-trade and procurement share one spendable cash pool with optional fixed cash reserve and half-month upkeep reserve floor (`cashReserveCredits`, `reserveHalfMonthUpkeep`).
  - Auto-trade trades on verified vanilla, Nexerelin and LTV submarkets no longer grant direct trading profit XP by default (`suppressAutoTradeXP`), while keeping normal market updates and full trade reputation.
  - Sale, cargo-loss and offload notices drop the principal-refund and settlement-channel boilerplate; the settlement rule now appears once in each fleet's intel entry.
- **Better trade planning and multi-fleet coordination.**
  - Task groups buy from actual market stock, calibrate travel times to each fleet's burn level, and share marginal prices and shadow budget pricing across fleets.
  - Mixed cargo packing jointly optimizes hold room and capital; in-flight legs check live margins and can divert to better markets; idle relocation weighs market size, imbalances and distance with en-route backhauls.
  - Procurement routing prioritizes scarce items and avoids resetting slow-restocking submarkets when browsing.
- **Loot Dispatch cache costs and lifetime.**
  - Cache materials now use a sublinear square-root curve (15 heavy machinery and 15 base supplies, plus 30 metals and 25 supplies at 1,000 cargo space scaling with the square root of space).
  - Cache lifetime (120 days normal, 60 days Extended) tracks cumulative ground time so repeatedly cancelling and dropping cargo cannot reset the timer.
  - Calling off a procurement or transfer order flies cargo and towed ships physically back to storage instead of moving them instantly.
- **Version metadata.** `mod_info.json` and `the_invisible_hand.version` now declare `0.98.5a-RC10`; the jar is still compiled against the 0.98a API so the same download works on both 0.98.5a and 0.98a.

### Fixed
- Supported Starsector 0.98.5a's updated officer salary API.
- Fixed auto-trade arrival checks that could match coordinates across different star systems.
- Fixed military submarket legality checks, Loot Dispatch and Clear Stock sell-price multipliers (weapons, fighters, personnel, and 0.98.5a commodity multipliers), and open-market legality filtering on sales.
- Fixed auto-trade offloading moving unsellable items into unauthorized storages.
- Fixed task groups losing their order to autonomous Nexerelin patrols when a `WAIT_ORBIT` hold segment was treated as a travel segment.
- Fixed delivery-to-player task groups parking on the rendezvous star and spamming Nexerelin "Arrived at ..." notices instead of homing in on you inside the confirmed system.
- Fixed negative pre-epoch campaign timestamps preventing handover deadlines from firing and distorting rare-item snapshot age and stale flags.
- Fixed race conditions against LTV-Economy's background loop that could cause false "sale would lose money" reroutes, while keeping clean compatibility when LTV-Economy is absent.
- Fixed replacement-ship locks across concurrent orders, wish sub-orders overbuying on replan, and repeated battle-reconciliation log spam.

## v2.2.0

### Added
- **Procurement.** A task group buys ships, weapons, fighters, hullmods, special items and commodities at markets across the sector, and brings them to you or to one of your storages.
  - "Procurement..." opens a window that searches what open and military markets sell. It has tabs for ships, weapons, fighters, hullmods & items, and commodities, and shows the cheapest price, the stock and the nearest market for each entry. Opening it refreshes every market's stock.
  - The group plans its route through the markets. It buys at a cheaper market farther away only if that saves at least the new "Detour Cost per Day" setting (1,000 credits by default) for each day it adds to the trip.
  - On arrival it pays what each market asks, but skips anything more than the new "Price Tolerance" setting (10% by default) above the price you confirmed. A ship sold to someone else before the group gets there is replaced by the cheapest ship of the same hull within that limit.
  - Credits are taken at each purchase, and buying stops when they run out.
  - Bought ships are towed. Towing burns fuel in hyperspace, which is charged on delivery.
  - Delivered to a storage, goods go into it and ships are mothballed there. Delivered to you, see the handover below.
  - Hovering over Confirm shows the markets to visit, the cost, the delivery time, and anything that is not for sale or does not fit aboard.
  - Each order has an intel entry with its route, what it bought and what it spent. Its "Stop buying" button ends the order; anything already bought is still delivered.
- **Storage transfer.** A task group fetches goods and ships from one of your storages. It takes them to another storage, to you, or into a colony's resource stockpile, or it sells the goods at a market.
  - To a storage or a market, it makes trips until everything is moved or sold. Ships all go in tow on the first trip.
  - To you, it makes one trip. Goods that do not fit stay in the storage.
  - A sale pays market prices less tariffs. Goods the market does not buy go back to the storage. Special items and protected goods (AI cores by default) cannot be sold.
  - Goods delivered into a stockpile cost nothing when the colony draws on them against shortages. A stockpile takes commodities only, and the colony must be set to draw on it.
  - Each transfer has an intel entry. Its "Call off the transfer" button ends the transfer, and whatever the group carries goes back to the source storage.
- **Standing transfers.** A task group repeats a transfer on a schedule: every 14, 30 or 90 days, whenever a load would fill half its hold, or early each month after custom production arrives.
  - **Gather**: bring goods from several storages into one storage, along with their ships if you choose.
  - **Clear stock**: sell what piles up in storages, keeping the amounts you pick. Special items and protected goods are never sold.
  - **Keep stocked**: whenever a storage or a colony's stockpile holds less than the amounts you pick, bring goods from other storages.
  - A task group takes up to 6.
  - An auto-trading group first sells its cargo, then makes the run, then trades again. A run waits while the group is on a Nexerelin raid, rebuild or resupply run.
  - Each standing transfer has an intel entry with buttons to run it now, pause or resume it, call off the run under way, or delete it. Change it from the task group's menu.
  - When a storage is no longer open to you, the task group is gone or a run stops early, the standing transfer pauses and tells you once.
- **Storage overview.** "View storages..." lists every storage you can use, with what it holds and how far away it is. You can search the storages for an item or ship by name, and pick one to start a transfer from it. Every storage choice in the mod opens this window.
- **Handover.** A task group bringing purchases or cargo to you is marked with a "!" until you take everything, and hails you when it arrives. Take everything at once, some or all of the goods, some or all of the ships, or send the rest to a storage. If you pick "Later", the group follows you, and its comm link offers the handover again.
- New settings: Procurement notifications, Transfer notifications, Price Tolerance, Detour Cost per Day, and Minimum Margin per Day of Travel.

### Changed
- The task group's "Auto-trade" submenu is now "Logistics & trade". Its options keep their places: an option that cannot be used right now is greyed out, and hovering over it says why.
- An order you leave unfinished in the procurement, transfer or standing-transfer menu is still there when you open the menu again. It is not kept in saves.
- Loot Dispatch: "Store at a storage chosen on the map..." is now "Store at another storage...", which opens the storage list.
- Purchase notices no longer repeat that the cost is charged when the cargo sells; the intel entry says so.
- Auto-trade: a trip must earn at least 1% of its cargo's price for each day it takes (new setting "Minimum Margin per Day of Travel"). Thin trades on long trips often ended in a loss once prices drifted.
- A fleet that finds nothing to trade relocates to the cluster with the most markets for each of your trade fleets already working there, instead of the busiest cluster.
- Chinese translation: uses the vanilla and Nexerelin terms 特遣队 (task group) and 资源库存 (resource stockpile).

### Fixed
- A trade fleet that was between trades when you saved, and that you kept playing without reloading, lost part of its next cargo: the game had rebuilt its empty hold with room for 1000 units, and the fleet dumped the rest. Goods that do go missing on the way now get their own message and no longer count against the sale.
- The confirm buttons of the mod's windows and of its goods, ship and map pickers click like the game's other buttons; the game gives these no sound.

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
