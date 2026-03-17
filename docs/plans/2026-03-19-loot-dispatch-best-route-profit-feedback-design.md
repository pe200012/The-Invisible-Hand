# Loot Dispatch Best Route Profit Feedback

## Background
Manual destination selection already prints an estimated-profit line after the player confirms a target market. The user wants the same feedback when the `Best route` shortcut auto-selects a destination.

## Problem
`Best route` currently prints only `Best route selected: <market>.` even though the chosen `MarketChoice` already contains the estimated profit for that route.

## Questions and Answers
- Q: Should the picker show profit again?
  - A: No. Picker remains profit-free.
- Q: Should `Best route` show the same estimated-profit line as manual target selection?
  - A: Yes.
- Q: Should the profit formatting stay consistent with manual selection?
  - A: Yes. Reuse the same formatter.

## Design
- Extend `LootDispatchTargetSelectionFormatter` with a best-route-specific confirmation helper.
- Reuse the same credit formatting logic for both manual target selection and best-route auto-selection.
- Update `LootDispatchTransferDialogPlugin.chooseBestRoute()` to print:
  - `Best route selected: <market>.`
  - `Estimated profit: <credits>`
- Keep picker info unchanged.

## Implementation Plan
1. Add failing formatter test for best-route feedback.
2. Verify red.
3. Extend formatter with best-route helper.
4. Update dialog plugin best-route branch to use the formatter and print estimated profit.
5. Run focused tests, full test suite, and compile verification.

## Examples
- ✅ `Best route selected: Jangala.`
- ✅ `Estimated profit: 12,345 credits`
- ❌ No profit line should reappear in picker info.

## Trade-offs
- Slightly extends the formatter API, but keeps output text consistent across manual selection and best-route selection.
