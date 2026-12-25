THE INVISIBLE HAND - CONFIGURATION

Settings live in data/config/tih_config.json. If LunaLib is installed, the same settings
appear in its in-game menu, and values saved there take precedence over the file.
Changes in LunaLib apply immediately; changes to the file apply after restarting the game.

minProfitPerDay  (default: 100)
  Minimum Profit per Day: Routes earning less than this many credits per day, after the fuel Nexerelin charges for the trip, are ignored. Lower it if fleets idle in sparse or very large sectors.

minMarginPerDayPercent  (default: 1)
  Minimum Margin per Day of Travel (percent): A trip must earn at least this percentage of its cargo's price for each day it takes, because prices drift while the cargo is under way. Raise it if long trips often end in a loss; lower it if fleets sit idle.

maxCreditsUsagePercent  (default: 100)
  Credit Usage Cap (percent): Share of your usable credits plus capital already invested in auto-trade that fleets may commit. Based on real credits after debt, reserves and unpaid legacy balances; unpaid monthly profits do not count until paid out.

cashReserveCredits  (default: 0)
  Fixed Cash Reserve: Minimum credits auto-trading must leave untouched in your wallet. The higher of this value and the locked half-month upkeep reserve applies.

reserveHalfMonthUpkeep  (default: true)
  Reserve Half-Month Upkeep: Lock a snapshot of half a month's estimated task-group upkeep at the start of each month or trading run as a cash floor. Automatic purchases do not shrink this floor.

suppressAutoTradeXP  (default: true)
  Isolate Auto-Trade Profit XP: Prevent auto-trade buys, sales and offloads on verified vanilla and LTV submarkets from adding direct trading profit XP. Market records and full trade reputation are preserved.

multiFleetCoordinationEnabled  (default: true)
  Multi-fleet Coordination: Groups share the credit cap and divide up market surpluses and shortages. They still reserve stock for each other when this is off.

payTariffs  (default: true)
  Pay Tariffs: Trade fleets pay open market tariffs and any black market bribes on purchases and sales. Turn this off to waive both, making more routes profitable.

idle.relocationEnabled  (default: true)
  Relocate When Idle: A fleet that finds no route for a while moves to a nearby group of markets where fewer of your fleets trade, and tries again. Task groups with an idle location wait there instead.

idle.relocateAfterDays  (default: 10)
  Days Before Relocating: How many days a fleet idles without a route before it relocates.

notifications.buy  (default: false)
  Purchase Notifications: Show a message when a fleet buys cargo.

notifications.sell  (default: true)
  Sale Notifications: Show a message when a fleet sells cargo.

notifications.offload  (default: true)
  Offload Notifications: Show a message when a fleet sells leftover cargo before trading.

notifications.idle  (default: true)
  Idle Notifications: Show a message when a fleet cannot find a route.

notifications.relocation  (default: true)
  Relocation Notifications: Show a message when an idle fleet relocates.

notifications.dispatch  (default: true)
  Loot Dispatch Notifications: Show messages about loot dispatches.

notifications.procurement  (default: true)
  Procurement Notifications: Show messages about procurement orders: purchases, deliveries and problems.

notifications.transfer  (default: true)
  Transfer Notifications: Show messages about storage transfers: pickups, deliveries, sales and problems.

notifications.firstPurchase  (default: true)
  First Purchase Notification: Announce each fleet's first purchase after auto-trade starts, even when purchase notifications are off.

notifications.summaryDays  (default: 7)
  Report Interval (days): Every this many days, show one report on all trade fleets: trades, profit, best fleet and idle fleets. 0 turns reports off.

dispatch.maxActive  (default: 2)
  Maximum Active Dispatches: Maximum number of active loot dispatches at once, including cargo awaiting pickup.

dispatch.protectedCommodities  (default: ["alpha_core", "beta_core", "gamma_core"])
  Protected Commodities: Comma-separated commodity IDs excluded from market sales. Protected items and special cargo can still be delivered to storage.

dispatch.cooldownDays  (default: 7)
  Cooldown (days): Days after confirming a dispatch before Loot Dispatch can be used again. Set to 0 to disable.

dispatch.requireCacheSite  (default: true)
  Caches Need a Planet or Asteroid: A cargo cache can only be built next to an uncolonized planet without a decivilized population, or an asteroid. Off: the cargo is left in space where your fleet is.

dispatch.requireUnseen  (default: true)
  Build Caches Unseen: No fleet other than your own may have your fleet on its sensors while you build a cache.

dispatch.cacheMachinery  (default: 15)
  Cache Heavy Machinery: Heavy machinery every cache uses up.

dispatch.cacheSupplies  (default: 15)
  Cache Base Supplies: Base supplies every cache uses up.

dispatch.cacheMetalsPer1000  (default: 30)
  Metals at 1,000 Space: Metals used at 1,000 units of cargo space; scales with the square root of cargo space.

dispatch.cacheSuppliesPer1000  (default: 25)
  Extra Supplies at 1,000 Space: Extra supplies used at 1,000 units of cargo space; scales with the square root of cargo space.

dispatch.cacheLifetimeDays  (default: 120)
  Cache Lifetime (days): Days until salvagers empty a cache, or cargo a carrier left behind, that no carrier collected. 0 keeps it for good.

dispatch.extendedCacheLifetimeDays  (default: 60)
  Extended Cache Lifetime (days): Days until salvagers empty a loot cache or drop in Extended Mode. 0 keeps it permanently. Frozen when the site is created and cumulative across re-drops.

dispatch.handoverFollowDays  (default: 7)
  Handover Follow Window (days): Days a carrier waits beside you after first rendezvous in normal mode before returning to authorized storage.

dispatch.extendedHandoverFollowDays  (default: 3)
  Extended Handover Follow Window (days): Days a carrier waits beside you after first rendezvous in Extended Mode before returning to authorized storage.

dispatch.handoverFeeMult  (default: 1)
  Handover Fee Multiplier: Scales the remote player-handover dispatch fee. 0 disables the fee; same star system or direct hyperspace contact is always free.

dispatch.offlineDelayMult  (default: 1)
  Offline Command Delay Multiplier: Scales command delivery delay when outside comm relay coverage. Reconnecting to a relay delivers queued commands immediately.

dispatch.fuelReservePercent  (default: 20)
  Extended Fuel Reserve (percent): Extra travel fuel reserve kept by carriers on Extended Mode remote fuel handovers, excluding customer fuel bound for your fleet.

dispatch.courierFeePercent  (default: 15)
  Courier Commission (percent): Share of sale proceeds charged by a chartered courier. Your own task groups charge no commission.

dispatch.courierStoreFeePerUnitLy  (default: 0.25)
  Courier Freight Rate: Credits charged by a chartered courier per unit of cargo per light-year for storage deliveries.

dispatch.courierFreighterPoints  (default: 40)
  Courier Fleet Size: Freighter fleet points of a chartered courier. Larger couriers carry more cargo but require more fuel and supplies, which you pay for up front.

dispatch.courierEscortFP  (default: 20)
  Extended Courier Escort FP: Combat fleet points attached to hired couriers in Extended Mode. Normal mode always uses 0 escort points and charges no escort fee.

dispatch.useTradingTaskGroups  (default: true)
  Allow Auto-Trading Task Groups: Allow auto-trading task groups to carry loot dispatches. They pause trading while they carry one and resume once they deliver.

procurement.priceTolerancePercent  (default: 10)
  Price Tolerance (percent): A task group skips goods whose price rose more than this far above the price you confirmed, e.g. after other buyers emptied the cheap stock.

procurement.detourCostPerDay  (default: 1000)
  Detour Cost per Day: A task group buys at a cheaper market farther away only if that saves at least this many credits for each day it adds to the trip. Lower it to save credits, raise it for faster deliveries.

procurement.rareIntelGating  (default: auto)
  Rare Intel Gating (auto/on/off): Gate rare procurement items (ships, weapons, fighters, hullmods, special items) behind visited port snapshots and finite wishlists. auto enables this in Extended Mode only; on or off overrides it in any mode.

procurement.intelFreshDays  (default: 7)
  Rare Intel Freshness (days): Days a rare-item channel snapshot stays marked fresh in Extended Mode before showing as an outdated lead.

procurement.wishIntervalDays  (default: 3)
  Wishlist Contact Interval (days): Days between player-wide rotating wishlist contact polls (up to 5 eligible channels per poll).

procurement.wishExpiryDays  (default: 30)
  Wishlist Expiry (days): Default lifetime in days for newly created finite-quantity procurement wishes.

cacheRefreshDays  (default: 1)
  Market Data Refresh (days): How often to estimate stock and check prices, supply and demand for planning. Shorter intervals use more CPU.

routeSearchMaxSourcesPerCommodity  (default: 8)
  Sources per Commodity: How many of the cheapest markets are considered as sources for each commodity. Raise it in sectors with many markets.

routeSearchMaxDestsPerCommodity  (default: 8)
  Destinations per Commodity: How many of the best-paying markets are considered as destinations for each commodity.

travelCacheMaxEntries  (default: 5000)
  Travel Cache Size: Number of market-to-market travel times kept in memory. 0 disables the cache.

commodityBlacklist  (default: [])
  Commodity Blacklist: Comma-separated commodity IDs that fleets never trade.

marketBlacklist  (default: [])
  Market Blacklist: Comma-separated market IDs that fleets never trade at.

tradeFuel  (default: true)
  Trade Fuel: Allow trading fuel. Fuel goes into the fleet's free fuel tank space, and can travel with cargo in the holds.

tradeOnlyImbalances  (default: false)
  Trade Only Imbalances: Only buy where a market has excess and only sell where a market has a shortage, as v1 did. Off: fleets also trade on plain price differences, which finds far more routes in stable sectors.

priceTradeMinMargin  (default: 0.1)
  Price Trade Safety Margin: Buying beyond a market's excess, or selling beyond its shortage, must earn at least this share of the purchase cost, because prices can shift before the cargo arrives. 0.1 means 10 percent.

idle.relocationRadiusLy  (default: 10)
  Relocation Radius (light-years): Markets within this distance of each other count as one trading region when choosing where to relocate.

multiHopLookaheadDepth  (default: 2)
  Lookahead Depth: Number of trade legs planned ahead (1 to 3). Higher is smarter and slower.

multiHopBeamWidth  (default: 5)
  Beam Width: Number of partial plans kept at each planning step.

multiHopCandidatesPerHop  (default: 5)
  Candidates per Leg: Number of best legs expanded at each planning step.

multiHopFutureDiscountPerHop  (default: 0.85)
  Future Leg Discount: Weight of each later leg compared with the one before it (0 to 1). Lower values prefer immediate profit.

multiHopUncertaintyPenaltyPerDay  (default: 0.03)
  Uncertainty Penalty per Day: Score discount per day of travel; long trips are riskier because prices change on the way.

multiFleetReplanCooldownDays  (default: 0.5)
  Replan Cooldown (days): Minimum days between two planning attempts of one fleet.

multiFleetPlanningSlotSpacingDays  (default: 0.1)
  Planning Spacing (days): Minimum days between planning attempts of any two fleets, to spread out the CPU cost.

quantityScaling.quadratic  (default: 200)
  Quantity Scaling (quadratic): The most of one commodity a trade may move is size times size times this, plus size times the linear value, using the smaller market's size.

quantityScaling.linear  (default: 100)
  Quantity Scaling (linear): Linear part of the largest trade size; see the quadratic value.

economyScoring.excessBonusMax  (default: 0.05)
  Excess Supply Bonus: Score bonus for buying where supply is in excess; 0.05 adds 5 percent.

economyScoring.deficitBonusMax  (default: 0.075)
  Shortage Bonus: Score bonus for selling where there is a shortage.

economyScoring.disruptionBonus  (default: 0.2)
  Disruption Bonus: Score bonus for selling to blockaded or trade-disrupted markets.

insurance.basePercent  (default: 0.5)
  Route Insurance Base Rate (percent): Base route insurance rate charged on loaded STG legs in normal mode. Always 0 in Extended Mode and never added to hired couriers.

insurance.riskPercent  (default: 4.5)
  Route Insurance Risk Rate (percent): Maximum risk-scaled route insurance surcharge in normal mode before escort discounts.

insurance.escortDiscountPercent  (default: 65)
  Escort Insurance Discount (percent): Maximum share of the risk portion waived when active combat escorts meet the cargo demand.

balance.unshieldedFleets  (default: auto)
  Unshielded Logistics Fleets (auto/on/off): Remove artificial anti-engagement flags from trade and logistics fleets (real encounters, 0 route insurance, courier combat escorts). auto enables this in Extended Mode only; on or off overrides it in any mode.

balance.networkOperatingFee  (default: auto)
  Auto-Trade Network Operating Fee (auto/on/off): Apply the standalone diminishing-returns monthly operating fee on realized auto-trade profit. auto enables this in Extended Mode only; on or off overrides it in any mode (falls back to 200k threshold, exponent 2 outside Extended).

history.maxSize  (default: 50)
  Trade History Size: Number of trades remembered per fleet. Trades of the last 90 days are kept regardless, for the average profit per day.

history.displayCount  (default: 10)
  Trades Shown in Intel: Number of recent trades listed in the fleet's intel entry.

fleetBehavior.arrivalDistance  (default: 300)
  Arrival Distance: Distance at which a fleet counts as having reached a market.

fleetBehavior.taskTimeLimit  (default: 999999)
  Task Time Limit (days): Length of the Nexerelin task that keeps the group trading. Leave it high.
