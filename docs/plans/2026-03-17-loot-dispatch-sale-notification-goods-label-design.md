# Loot Dispatch Sale Notification Goods Label Revision

## Background
User wants the sale-complete notification to show sold goods information instead of only a raw sold-unit count. If multiple different goods were sold, the notification should display `mixed`.

## Problem
The previous sale-complete notification included a line like `Sold units: 87`, which did not tell the player what was sold. The revised UX should communicate sold goods identity while remaining concise.

## Questions and Answers
- Q: Should the notification show only the sold-goods label, or both goods label and units?
  - A: Show a single combined line in the format `Sold goods: <number> <goods name/mixed>`.
- Q: What should be shown when multiple different goods were sold?
  - A: `mixed`.

## Design
- Add a small pure helper in `LootDispatchNotificationFormatter.kt` to summarize sold goods names:
  - one distinct sold kind -> that goods name
  - multiple distinct sold kinds -> `mixed`
- Update sale-complete notification formatting to replace the old `Sold units: %s` line with:
  - `Sold goods: %s %s`
- Keep the approved coloring style by highlighting both dynamic values on that line.
- In `LootDispatchManager.executeSaleAtMarket(...)`, collect sold goods names from the actual sold stacks and pass the summarized label into the sale notification.
- Extend `SellExecutionResult` / `DispatchRecord` to carry the summarized goods label so the notification stays consistent with the real sale result.

## Implementation Plan
1. Update formatter tests to assert the new sold-goods summary helper and combined line format.
2. Verify the focused test fails for the expected reason.
3. Implement the helper and update sale notification formatting.
4. Collect sold goods names during sale execution and propagate the summarized label.
5. Re-run focused tests, full suite, and compile verification.

## Examples
- ✅ One commodity sold -> `Sold goods: 87 Ore`
- ✅ One weapon sold -> `Sold goods: 2 Heavy Mortar`
- ✅ Ore + weapons sold -> `Sold goods: 87 mixed`

## Trade-offs
- This is more informative than a raw unit count.
- `mixed` keeps the notification compact but intentionally sacrifices detail for multi-item sales.

## Implementation Results
- Updated `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchNotificationFormatter.kt` with `summarizeSoldGoodsName(...)` and the combined `Sold goods: %s %s` line format.
- Updated `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchManager.kt` to collect sold goods names during real sale execution, propagate the summarized label in `SellExecutionResult`, and carry it through `DispatchRecord`.
- Updated `src/test/kotlin/theinvisiblehand/dispatch/LootDispatchNotificationFormatterTest.kt` to verify single-kind and mixed summaries plus the new notification line structure.

## Verification
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test --tests theinvisiblehand.dispatch.LootDispatchNotificationFormatterTest --tests theinvisiblehand.dispatch.LootDispatchDispatchRecordTest`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew compileKotlin`
- all passed.

## Deviations
- No design deviations.
