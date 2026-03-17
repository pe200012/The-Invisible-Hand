# Loot Dispatch Dispatch/Selling/Notification Revision

## Background
User wants the loot dispatch flow completed so that after the player confirms Dispatch, the dispatch fleet travels to the selected destination, sells eligible loot there, returns the credits to the source/player fleet, and uses the loot-dispatch icon in notifications.

## Problem
The existing implementation already had route stages (`TRAVEL_TO_SELL`, `SELLING`, `RETURN_TO_PLAYER`, `MERGE_BACK`) and basic sale execution, but user-facing completion behavior was incomplete. The user requested notifications both when dispatch begins and when the sale/credit return completes. Later they clarified that the loot fleet does not need to merge back to the player after sale.

## Questions and Answers
- Q: Which notification timing is required?
  - A: Option B. One notification when dispatch begins, and one notification when sale/credit return completes.
- Q: Which icon should the notifications use?
  - A: `graphics/icons/loot-dispatch.png`.
- Q: Should the fleet return after a successful sale?
  - A: No. After sale, the dispatch fleet should complete at the market rather than physically merge back.

## Design
- Keep the current staged fleet-script flow for spawn, intercept, transfer, travel, and sale.
- Add dispatch progress bookkeeping to `LootDispatchManager.DispatchRecord`:
  - cumulative revenue
  - cumulative sold units
  - launch notification sent flag
  - sale notification sent flag
- Launch notification:
  - Trigger when `Dispatch` is successfully committed to a target market.
  - Use `MessageIntel` with icon `graphics/icons/loot-dispatch.png`.
- Sale-complete notification:
  - Trigger after `executeSaleAtMarket(...)` computes sale revenue and credits have been returned.
  - Use the same icon.
- Credit handling:
  - Return credits to the recorded source fleet when possible.
  - Fall back to the player fleet if the source fleet is missing.
- Successful sale completion:
  - finish at the market
  - do not fly back to the player
  - any residual cargo is merged back immediately to the credit recipient before despawn to avoid cargo loss

## Implementation Plan
1. Add tests for dispatch record bookkeeping and notification formatting.
2. Verify the tests fail for the expected reason.
3. Extend `DispatchRecord` and add notification formatting helpers.
4. Emit launch notification when dispatch begins.
5. Emit sale-complete notification when sale execution finishes and credits are returned.
6. Complete the dispatch at market after sale instead of returning.
7. Verify focused tests, full suite, and compile.

## Examples
- ✅ Player selects Jangala and confirms Dispatch -> notification: dispatch launched for Jangala, using loot-dispatch icon.
- ✅ Fleet reaches Jangala, sells ore/weapons, and credits are added back -> notification: sale completed, credited amount shown, using loot-dispatch icon.
- ✅ Source fleet missing at sale time -> credits go to player fleet instead of being lost.
- ✅ Successful sale does not require a physical return trip.

## Trade-offs
- This keeps the existing architecture and minimizes risk.
- It adds small persistent state to dispatch records to prevent duplicate notifications.
- Residual cargo is returned immediately on successful sale cleanup instead of via a return trip.

## Implementation Results
- Added `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchNotificationFormatter.kt` for testable notification content and icon path.
- Extended `DispatchRecord` with cumulative sale bookkeeping and completion helper methods.
- Updated `launchDispatchToMarketInternal(...)` to send a launch notification once.
- Updated `executeSaleAtMarket(...)` to:
  - credit the source fleet or fall back to the player fleet
  - emit a sale-complete notification once
  - return residual cargo immediately to the same recipient to avoid loss
- Updated `LootDispatchFleetScript.advanceSelling(...)` so successful sales complete at market and despawn the dispatch fleet instead of returning.
- Updated `InvisibleHandModPlugin` to load the loot-dispatch notification icon.

## Verification
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test --tests theinvisiblehand.dispatch.LootDispatchDispatchRecordTest --tests theinvisiblehand.dispatch.LootDispatchNotificationFormatterTest`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew compileKotlin`
- all passed.

## Deviations
- Instead of letting any residual cargo remain on the dispatch fleet after sale, the implementation merges it back immediately to the source/player fleet before despawn. This preserves items without requiring a return trip.
