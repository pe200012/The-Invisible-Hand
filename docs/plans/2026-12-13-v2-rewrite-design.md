# v2.0.0 rewrite design

## Goals

- Keep every v1.0.x save loadable and keep running auto-trade fleets running after the upgrade.
- Fix the defects reported in the forum thread:
  - `minProfitPerDay` from the JSON file and from LunaLib is ignored. Route search reads a fleet memory key that nothing writes, so the threshold is always 100.
  - The per-fleet intel disappears unless the player stars it. `AutoTradeIntel` has no intel tags, so it is only listed while it is "new".
  - Fleets idle forever when no route exists near them (UAF, Wide Horizons, Pengerstick).
  - Notifications cannot be muted.
- Ship the features the thread asked for:
  - idle relocation
  - per-category notification toggles
  - "go to a market, then start auto-trading"
  - Loot Dispatch
  - externalized text with a Chinese translation
- Make the trading logic testable without the game, and make CI build something.

Behaviour that has been proven in play is kept:

- Nexerelin integration: `AutoTradeTask`, route-segment sync, safety flags.
- Pricing: `getSupplyPrice` / `getDemandPrice` with player prices.
- Nex-style trade impact.
- The route scoring formula.

## Build

Two Gradle projects:

| Project | Content | Dependencies | Runs in CI |
|---|---|---|---|
| `:core` (`core/`) | Pure Kotlin: settings model, route search, planner, budget, scheduler, auto-trade state machine, dispatch rules | Kotlin stdlib only | yes |
| root | Starsector integration, data files, packaging | `compileOnly` game, Nexerelin, LazyLib, LunaLib jars, located through `gradle.properties` | no (needs proprietary jars) |

- **Jar**: the mod jar contains the classes of both projects.
- **Kotlin**: `apiVersion`/`languageVersion` are 2.1, matching the Kotlin 2.1.20 runtime that LazyLib ships.
- **JVM**: `jvmTarget` is 17, matching the game JRE.
- **Version consistency**: `mod.version` in `gradle.properties` is the single version number. `verifyModMetadata` fails the build when `mod_info.json`, `the_invisible_hand.version` or the top `CHANGELOG.md` entry disagree. This is the v1.0.0 "mod_info still says 0.1.0" bug.
- **Packaging**: `packageMod` produces `TheInvisibleHand-<v>.zip` and `TheInvisibleHand-<v>-zh_CN.zip`. The second applies `localization/zh_CN/` over `data/`.

## Persistence contract

The game serializes with XStream and calls `ignoreUnknownElements()` (verified in `CampaignGameManager`). It follows that:

- An element whose **class** is missing crashes the load.
- An element whose **field** is missing is skipped, together with its subtree.

Consequences:

1. **Frozen class names**: any class that ever reached a save keeps its fully qualified name forever. Live classes in that list:
   - `theinvisiblehand.AutoTradeTask`, the Nex task;
   - `theinvisiblehand.abilities.LootDispatchAbilityPlugin`, the ability plugin.
2. **Legacy shells** in `theinvisiblehand/legacy/LegacyV1.kt` (package `theinvisiblehand`). A skipped subtree must not hold the first occurrence of a game object, because later references to it would fail, so:
   - `TradeFleetScript`, `TradeRoute` and `TradePlan` keep every v1 field: routes reference markets.
   - `AutoTradeIntel` keeps `fleet` and `tradeHistory`, and `TradeRecord` keeps its fields.
   - `TIHTradeCoordinator` held only strings and numbers. Its shell has no fields, so `Reservation` and `PlanningBudgetQueue` are skipped with it, and the v1.0.0 and v1.0.1+ layouts of `budgetQueue` both load.
3. **New persisted classes** keep only IDs and numbers, never `MarketAPI`. They implement `readResolve()` to replace nulls left by XStream, which bypasses constructors and initializers.
4. **Migration**: `SaveMigrationV1` runs in `onGameLoad`, is idempotent, and does the following:
   - turns each fleet that has `$tih_trading` set into an agent, using the v1 memory keys (phase, leg, buy cost, profit) and the legacy intel history;
   - removes the legacy scripts, intel, coordinator and memory keys.

## Auto-trade architecture

`AutoTradeManager` is a single persisted sector script that owns one `AutoTradeAgent` per fleet. It replaces the per-fleet `TradeFleetScript` and the coordinator singleton:

- **Budget and market-flow reservations are derived each time from the agents' plans.** Budget comes from each fleet's current leg only, because later legs are paid from earlier proceeds. Market flow counts the current and the queued legs, so a second fleet does not plan the same chain. No persisted ledger exists, so it cannot go stale. This removes the expiry and queue logic behind the v1.0.1 / v1.0.2 bugs.
- **Planning throttle**: at most one agent plans per `planningSlotSpacingDays`. The agent that planned least recently goes first, which gives fairness without a queue.
- **Planning stays inside the budget**: the planner receives the available budget, so a chosen leg always fits it. "Waiting for global budget" becomes an idle reason, not a deadlock.

The agent state machine lives in `:core` and talks to the game through ports (`TradeWorld`, `FleetPort`, `MarketPort`). Simulation tests drive it with fakes.

Phases:

```
STAGING -> OFFLOADING -> EVALUATING -> TO_SOURCE -> TO_DEST -> EVALUATING ...
                              |
                              v
                            IDLE -> RELOCATING -> EVALUATING
```

- **`STAGING`**: travel to a market the player picked before trading starts.
- **`IDLE`**: no route was found, or no budget is available. The agent retries at its normal cadence.
- **`RELOCATING`**: after `idle.relocateAfterDays` of idling, the agent moves to the accessible market whose neighbourhood holds the most accessible markets inside `idle.relocationRadiusLy`. It skips its current system and recent relocation targets.

Route rules. v1 required excess at the source and a shortage at the destination, capped at the smaller of the two, which leaves stable sectors with almost no routes (reported by IceFire; matches the "no profitable route" complaints in the forum thread). v2 caps each side separately:

- **Source**: its excess, or, when it has the goods at all (`getAvailable() > 0`), up to the market-size cap.
- **Destination**: its shortage, or, when it uses the goods (`getMaxDemand() > 0`), up to the market-size cap.
- **Both sides**: what other fleets already claimed is subtracted, and illegal commodities are skipped.
- **Payoff**: the price for the actual quantity decides whether the leg is worth it.
- **Market impact**: purchases and sales apply to the full quantity, like a player's own trades. Within the excess or shortage this equals v1's capped impact; beyond it, it makes prices react, so the same price gap cannot be harvested forever.
- **Stale prices**: the game folds trade impact into prices only at its economy updates, about every 3 days (`economyIterPerMonth` = 10). First tests showed a fleet losing money after selling into a market it had just sold to. Two safeguards follow:
  - A market side that any fleet has claimed is limited to its excess or shortage. Claims cover current and queued legs, plus every fleet's own trades of the last 3 days.
  - A leg that goes beyond excess or shortage must clear `priceTradeMinMargin` (10 percent of cost) after travel costs.
- **`tradeOnlyImbalances`** restores the v1 rule.

Route search also unifies the four near-identical v1 search functions into one: "from the fleet position" and "from market X" are the same search with a different origin.

## Settings

`SettingDefs` declares each setting once: JSON path, type, default, bounds, LunaLib ID and tab. That one list drives:

- reading `data/config/tih_config.json`;
- LunaLib registration, using the v1 field IDs so saved values survive and taking names and tooltips from `strings.json`;
- validation;
- a test that checks the shipped JSON against the defaults.

Settings are read when used. A LunaLib change also invalidates the market snapshot cache.

The defaults follow the shipped v1 JSON where code and JSON disagreed: `quantityScaling` is 200 / 100, not 10 / 50.

The LunaLib UI shows the common settings in a "General" tab. Search and planning tuning moves to "Advanced".

Removed: `impactPenalty.*`, which was unused since v1.0.0, and `multiFleetReservationExpiryDays`, because derived reservations cannot expire.

## Notifications and intel

- **Categories**: buy, sell, offload, idle, relocation and dispatch each have their own toggle. Buy notifications are off by default, because players asked for less noise.
- **Idle notices**: at most one per `idle.noticeCooldownDays`.
- **Intel tags**: `Trade`, the player faction, Nexerelin's `Special forces` and `Personal` tags (read from Nex strings when available). The intel therefore never vanishes.
- **Panel content**: cargo capacity, burn level, location, last trade, 30-day profit per day and history.

## Text and localization

- **Code text**: `data/strings/strings.json`, category `tih`, read through `Text`. Positional `%1$s` placeholders let translations reorder arguments.
- **CSV text** (rules options and tooltips, ability name and description): translated as overlay files in `localization/zh_CN/`, which is how Chinese packs for Starsector are distributed.
- **Rule commands**: registered through `ruleCommandPackages` (`theinvisiblehand.rulecmd`), no longer inside the vanilla package.
- **Test**: the English and Chinese string tables must have the same keys and the same placeholder indices.

## Loot Dispatch

Same player flow as the March prototype: ability, the fleet intercepts the player, then a dialog to pick the target and the cargo before dispatching.

| Problem in the prototype | v2 behaviour |
|---|---|
| Sold or returned whatever was in the dispatch fleet's cargo, including goods the fleet factory generated | Spawned cargo is cleared, and an explicit manifest records the transferred items. Only manifest items are sold or returned. |
| Commodity sales had no market impact | Commodity sales apply the vanilla player-sale impact (`addTradeModPlus`, `BaseSubmarketPlugin.TRADE_IMPACT_DAYS`). |
| Unsold items teleported into the player's cargo | The fleet flies back and hands them over in person (`RETURNING`). |
| Special items could be transferred although they are never sold | The transfer filter and the sell filter are the same rule. Protected commodities are configurable (default: AI cores). |
| A transient script handled spawn timing; a failed spawn left a record stuck forever | Pending spawns are records with a due time in the persisted manager. A failed spawn is reported and the record removed. |

Dispatch fleets get the same non-hostile flags as trade fleets. `dispatch.maxActive` limits how many can be out at once.

Destinations:

- **Store** (`DispatchMode.STORE`): the fleet hauls the manifest to a market where `Misc.playerHasStorageAccess` holds and moves it into that storage. AI cores and special items are allowed, because nothing is sold. Vanilla bills the monthly storage fees. If access is lost before arrival, the fleet brings the cargo back.
- **Trip cost**: both modes charge it when the fleet leaves, as supplies per day times travel days plus fuel per light-year times distance, at base prices. The dialog's "estimated profit" was already net of this cost, so charging it makes the estimate true.

## Out of scope

- Per-faction storytelling text for dispatch (`2026-03-20-loot-dispatch-storytelling-data-design.md`). The string table makes it a data-only change later.
- Targeting 0.98.5a. The build resolves game jars from `gradle.properties`, so recompiling against 0.98.5a is a property change.
