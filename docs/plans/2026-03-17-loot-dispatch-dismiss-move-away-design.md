# Loot Dispatch Dismiss Move-Away Behavior

## Background
User reported that choosing `Dismiss` leaves the loot dispatch fleet repeatedly intercepting the player.

## Problem
The previous dismiss behavior only closed the dialog. If cargo had not been transferred, the dispatch record remained in `WAITING_TRANSFER`, so `LootDispatchFleetScript.advanceWaitingTransfer(...)` kept reassigning intercept/orbit behavior toward the player. This made the fleet continue to follow/intercept instead of standing down.

## Questions and Answers
- Q: What should dismiss do?
  - A: Option B. The dispatch fleet should move away from the player, then disappear.
- Q: Should this apply even when no cargo was transferred?
  - A: Yes. Dismiss should be a stand-down command, not just a dialog close.

## Design
- Add a dedicated stand-down stage for loot dispatch.
- `Dismiss` transitions the dispatch to that stage instead of leaving it in `WAITING_TRANSFER`.
- Stand-down behavior in fleet script:
  1. compute a temporary target point away from the player fleet
  2. assign `GO_TO_LOCATION` toward that point
  3. once far enough away, complete/despawn the dispatch fleet
- If cargo had already been transferred, merge it back to the source/player fleet before stand-down cleanup so no cargo is lost.
- Keep this distinct from successful sale completion, which already despawns at market.

## Implementation Plan
1. Add failing tests for dismiss-state behavior in `LootDispatchMenuStateTest.kt` and `LootDispatchDispatchRecordTest.kt`.
2. Verify failure for the correct reason.
3. Add a new dispatch stage for stand-down.
4. Update dismiss action to enter that stage.
5. Implement fleet-script handling for moving away and despawning.
6. Re-run focused tests, full suite, and compile verification.

## Examples
- ✅ Player opens loot dispatch dialog and clicks Dismiss before transferring cargo -> fleet breaks off, moves away, then disappears.
- ✅ Player transferred cargo but dismisses before launch -> cargo is safely returned and the fleet moves away, then disappears.
- ❌ Dismiss leaves the fleet in `WAITING_TRANSFER` and it keeps intercepting the player.

## Trade-offs
- Adds one explicit stage, but fixes the root cause cleanly instead of relying on dialog-closure side effects.
- A temporary move-away behavior is more natural than instant despawn.

## Implementation Results
- Added `LootDispatchDismissPlan` and `LootDispatchMenuState.planDismiss()` so dismiss semantics are explicit and testable.
- Added `DispatchStage.STANDING_DOWN` and `DispatchRecord.markStandingDown(...)`.
- Replaced dismiss-time `sendDispatchBack(...)` logic with `dismissDispatch(...)` that:
  - optionally merges transferred cargo back to source/player
  - switches the dispatch into stand-down state
- Updated `LootDispatchFleetScript` to handle `STANDING_DOWN` by flying away from the player to a temporary token, then despawning once sufficiently far away.
- Updated the dialog dismiss branch to always issue the new dismiss/stand-down command.

## Verification
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test --tests theinvisiblehand.dispatch.LootDispatchMenuStateTest --tests theinvisiblehand.dispatch.LootDispatchDispatchRecordTest`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew test`
- `JAVA_HOME="/opt/openjdk-bin-17.0.17_p10" PATH="$JAVA_HOME/bin:$PATH" ./gradlew compileKotlin`
- all passed.

## Deviations
- No design deviations.
