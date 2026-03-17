# Loot Dispatch Protected Items Revision

## Background
User manually validated that the commodity picker now shows ordinary goods again. They then revised the definition of protected items.

## Problem
Current loot dispatch filtering protects operational commodities (supplies, fuel, crew, marines, hand weapons, heavy machinery). The user wants a different rule: AI cores, blueprints, and all special items must be protected, while ordinary goods, weapons, and fighter LPCs remain dispatchable.

## Questions and Answers
- Q: Which rule set was approved?
  - A: Option A. Allow ordinary goods, weapons, and fighters; block AI cores and all special items, including blueprints.
- Q: Should the change apply only to the picker UI?
  - A: No. The rule should be unified across picker construction, market preview, transfer, and sale execution.
- Q: Should the staged dispatch UX change?
  - A: No. Only item eligibility changes.

## Design
- Centralize dispatch eligibility rules in `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchSellableCargoRules.kt`.
- Commodity rule: all commodities are dispatchable except AI core commodity IDs.
- Weapons and fighter LPCs remain dispatchable.
- Special items are never dispatchable.
- Reuse the shared rule in:
  - `LootDispatchManager.buildCommodityPickerCargoInternal(...)`
  - `LootDispatchManager.collectSellableSelections(...)`
  - `LootDispatchManager.executeSaleAtMarket(...)`

## Implementation Plan
1. Replace the sellable-cargo rule tests so they reflect the approved protected-item policy.
2. Verify the focused test fails for the old commodity rule.
3. Update sellable-cargo rules and wire them into manager filtering.
4. Re-run focused tests, then the full suite.
5. Record implementation results.

## Examples
- ✅ Ore appears in the picker and can be dispatched.
- ✅ Weapons and fighter LPCs appear in the picker and can be dispatched.
- ❌ Alpha/Beta/Gamma cores do not appear in the picker and are not transferred.
- ❌ Blueprints and other special items do not appear in the picker and are not transferred.

## Trade-offs
- This follows the user’s revised intent exactly.
- It no longer protects operational goods, so dispatch can include supplies, fuel, and personnel commodities if present.
- The shared rule avoids UI/logic drift.

## Implementation Results
- Updated `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchSellableCargoRules.kt` to protect only AI core commodity IDs among commodities, keep weapons/fighters dispatchable, and block all special items.
- Updated `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchManager.kt` so picker construction, selection extraction, and sale execution all reuse the shared rules.
- Updated `src/test/kotlin/theinvisiblehand/dispatch/LootDispatchSellableCargoRulesTest.kt` to match the approved rule set.
- Verification:
  - `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test --tests theinvisiblehand.dispatch.LootDispatchSellableCargoRulesTest`
  - `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test`
  - both passed.

## Deviations
- No design deviations.
