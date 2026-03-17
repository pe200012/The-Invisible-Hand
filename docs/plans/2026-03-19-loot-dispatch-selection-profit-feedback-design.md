# Loot Dispatch Selection Profit Feedback

## Background
The loot dispatch market picker intentionally no longer shows predicted profit inside the picker info panel. The user now wants estimated profit to be shown only after a destination market is selected.

## Problem
Current destination selection confirms the chosen market name but does not tell the player the expected profit for that selected destination. We need to restore that feedback without reintroducing profit text into the picker UI itself.

## Questions and Answers
- Q: Should estimated profit return to the campaign entity picker info panel?
  - A: No. Keep picker info limited to market/system/travel time.
- Q: Where should estimated profit be shown?
  - A: In the dialog text panel after a destination market is selected.
- Q: Should this use ranking score or an explicitly named profit value?
  - A: Use an explicitly named `estimatedProfit` field so user-facing text does not depend on the ambiguous `score` name.

## Design
- Extend `LootDispatchManager.MarketChoice` with `estimatedProfit`.
- Keep `score` for ranking, but compute it from the same net-profit value for now.
- Add a pure helper `LootDispatchTargetSelectionFormatter` that formats:
  - selection confirmation line
  - estimated profit line text
- Update `LootDispatchTransferDialogPlugin.kt` so manual destination selection prints both:
  - `Target market set to <market>.`
  - `Estimated profit: <credits>.`
- Keep `LootDispatchPickerInfoFormatter` unchanged so picker info still omits profit.

## Implementation Plan
1. Add failing test for target-selection profit formatting.
2. Verify red for the expected missing symbol/behavior.
3. Add formatter and explicit `estimatedProfit` field.
4. Update manual destination selection feedback in the dialog.
5. Run focused tests, full test suite, and compile verification.

## Examples
- ✅ After selecting Jangala, dialog shows `Target market set to Jangala.` and `Estimated profit: 12,345 credits.`
- ✅ Picker tooltip still shows only market, system, and travel time.
- ❌ Picker tooltip should not regain predicted profit lines.

## Trade-offs
- This adds one more formatter/helper file, but keeps the dialog plugin light and the behavior easy to test.
- Naming the user-facing value `estimatedProfit` avoids future confusion if ranking `score` diverges from displayed profit later.
