# Loot Dispatch Notification Coloring

## Background
User wants loot dispatch notifications to be properly colorized. Existing notifications already use the loot-dispatch icon, but their lines are rendered as plain text with no highlighted dynamic values.

## Problem
Current `LootDispatchNotificationFormatter` only returns plain strings, and `LootDispatchManager.sendNotification(...)` renders each line without highlight metadata. This makes destination market, sold-unit count, and returned-credit amount harder to read and inconsistent with the existing trade-notification style.

## Questions and Answers
- Q: Which coloring scheme was approved?
  - A: Option A.
- Q: What does Option A mean exactly?
  - A: Launch notification: destination market name uses market color if available, otherwise highlight color. Sale-complete notification: market name uses market color, sold-unit value uses highlight color, credited amount uses positive green.

## Design
- Replace plain notification lines with structured line specs in `LootDispatchNotificationFormatter.kt`.
- Each line spec carries:
  - format string
  - highlight values
  - highlight colors
- Keep the formatter pure/testable by passing colors in from the manager.
- Launch formatter emits `Destination: %s` with the market name highlighted in market color.
- Sale formatter emits:
  - `Market: %s`
  - `Sold units: %s`
  - `Credits returned: %s`
  with per-line highlight colors matching the approved scheme.
- `LootDispatchManager.sendNotification(...)` renders each line via `intel.addLine(...)` with highlight arrays and colors.

## Implementation Plan
1. Update formatter tests to assert structured line metadata and colors.
2. Verify the test fails for the expected reason.
3. Refactor formatter content from plain strings to line specs.
4. Update manager notification rendering to honor highlight metadata.
5. Re-run focused tests, then full suite and compile verification.

## Examples
- ✅ Launch notification shows `Destination: Jangala` with `Jangala` in market color.
- ✅ Sale-complete notification shows `Sold units: 87` with `87` highlighted.
- ✅ Sale-complete notification shows `Credits returned: 12,345 credits` with the amount in positive green.

## Trade-offs
- Slightly more structure in notification content, but much better readability.
- Passing colors from manager to formatter keeps the formatter pure and easy to test.

## Implementation Results
- Refactored `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchNotificationFormatter.kt` to return structured notification lines with highlight values and colors.
- Updated `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchManager.kt` to:
  - pass market/highlight/positive colors into formatter calls
  - render notification lines with `intel.addLine(...)` highlight arrays and colors
- Updated `src/test/kotlin/theinvisiblehand/dispatch/LootDispatchNotificationFormatterTest.kt` to verify the approved coloring scheme.

## Verification
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test --tests theinvisiblehand.dispatch.LootDispatchNotificationFormatterTest`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew compileKotlin`
- all passed.

## Deviations
- No design deviations.
