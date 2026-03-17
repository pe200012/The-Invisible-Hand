# Loot Dispatch Commodity Profit Gating

## Background
Loot dispatch currently prints estimated profit after target selection, and after the previous tweak also after `Best route` selection. The user now wants profit text shown only when the player has explicitly selected a non-empty commodity subset, and also wants profit reprinted when the commodity selection changes.

## Problem
Current manual target selection can print profit even when no commodity subset was explicitly selected, because it falls back to all sellable cargo. Commodity changes currently print only stack/unit counts and do not refresh the target market's estimated profit.

## Questions and Answers
- Q: Should estimated profit be shown when no commodities were explicitly selected?
  - A: No. Only show profit when explicit commodity selection exists and is non-empty.
- Q: When commodity selection changes, should profit update even if no target market is selected yet?
  - A: No. Only print updated profit after commodity changes when a target market is already selected.
- Q: Should `Best route` still print profit?
  - A: Yes, because `Best route` already requires explicit non-empty commodity selection.

## Design
- Add a pure menu-state helper that decides whether target-profit feedback should be shown and, if so, returns:
  - target market id
  - explicit selection spec
  - whether source-fleet cargo or dispatch-fleet cargo should be used
- Add a manager helper that evaluates the currently selected target market for the current explicit selection, rather than only returning top-ranked markets.
- Update dialog behavior:
  - manual target selection prints profit only if menu state says profit feedback is enabled
  - best route continues to print profit
  - commodity picker confirmation prints updated target profit only when target market exists and explicit selection is non-empty

## Implementation Plan
1. Add failing tests for menu-state profit-feedback gating.
2. Verify red.
3. Add state helper and manager helper for evaluating the current target market.
4. Update dialog plugin to reuse one `showSelectedTargetEstimatedProfit()` path.
5. Run focused tests, full suite, and compile verification.

## Examples
- ✅ No commodity selection yet -> selecting target market prints no profit line.
- ✅ Target selected + non-empty commodity selection changed -> print updated estimated profit.
- ✅ Best route with explicit selection -> still prints profit.
- ❌ Target selected with no explicit commodity selection -> do not print profit.

## Trade-offs
- Adds a small amount of menu-state and manager plumbing, but avoids duplicating ad-hoc `selectedCargo != null` checks across multiple dialog branches.
