# Loot Dispatch Best Route Option

## Background
User wants a new loot dispatch dialog option that automatically chooses the best destination using the previous algorithm style.

## Problem
Loot dispatch previously required manual target-market selection. The user wanted a shortcut that reuses the existing route-scoring approach, but loot dispatch already has cargo and only needs the best sell destination, not a buy→sell trade loop.

## Questions and Answers
- Q: Should "best route" mean a real multi-hop trade route?
  - A: No. Approved option A: automatically choose the best target market, still as a single-hop loot sale.
- Q: Should it require an explicit commodity selection?
  - A: Yes. It must not fall back to all dispatchable loot; the player must select at least something first.
- Q: What should happen if player uses Best route without selecting cargo?
  - A: Show validation text only: `Select at least one commodity before using Best route.` Do not auto-open the commodity picker.
- Q: Should it immediately launch the fleet?
  - A: No. Keep staged UX: it should set the target market only. Player still clicks Dispatch separately.

## Design
- Add a new top-level dialog option: `Best route`.
- Selecting it validates that the player has an explicit non-empty commodity selection.
- If valid, reuse loot-dispatch market evaluation by taking the top-ranked result from the existing market-choice scoring path.
- Implement a manager/helper that returns the highest-ranked `MarketChoice` for the selected cargo subset.
- Update dialog state by setting the chosen target market exactly as if the player had picked it manually.
- Print a confirmation line such as `Best route selected: Jangala.`
- Keep the manual `Target market` option available.

## Implementation Plan
1. Add failing tests for best-route selection behavior in `LootDispatchMenuStateTest.kt`.
2. Verify failure for the expected reason.
3. Add a manager/helper method to select the top-ranked market choice for current cargo context.
4. Add the new dialog option and wire it to set target market without launching.
5. Run focused tests, full suite, and compile verification.

## Examples
- ✅ Player selected only one subset in the commodity picker -> `Best route` picks the best market for that subset only.
- ✅ After `Best route`, player can still inspect/change target before clicking Dispatch.
- ❌ Player has not explicitly selected cargo -> validation message only, no fallback to all loot.

## Trade-offs
- This preserves the staged loot-dispatch UX and avoids overloading dispatch into a multi-hop trader.
- Reusing existing market-choice scoring avoids duplicating route logic and keeps behavior consistent with current manual candidate ranking.

## Implementation Results
- Added `LootDispatchBestRoutePlan` and `LootDispatchMenuState.planBestRoute()` so the explicit-selection requirement is pure and testable.
- Added `LootDispatchManager.findBestMarketChoiceForDispatch(...)` as a thin wrapper over the existing ranked market-choice path.
- Added a `Best route` menu option in `LootDispatchTransferDialogPlugin.kt`.
- `Best route` now:
  - validates explicit non-empty commodity selection
  - selects the top-ranked market for that selected subset only
  - updates `Target market` without launching
  - prints a confirmation line
- Validation path now prints: `Select at least one commodity before using Best route.`

## Verification
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test --tests theinvisiblehand.dispatch.LootDispatchMenuStateTest`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew compileKotlin`
- all passed.

## Deviations
- No design deviations.
