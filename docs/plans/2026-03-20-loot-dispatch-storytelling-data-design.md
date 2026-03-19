# Loot dispatch storytelling data design

## Background
The loot dispatch feature currently hardcodes all player-facing text in Kotlin formatters and interaction code. The user wants to add faction-specific storytelling text for multiple scenarios such as greeting, target selection, commodity selection, dispatch, dismiss, and notifications. Gemini is being used to generate large text packs, so the project needs a data format that is easy to author, validate, and load without rewriting the mod around a new serialization stack.

## Problem
The current implementation spreads text across:
- `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchTransferDialogPlugin.kt`
- `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchNotificationFormatter.kt`
- `src/main/kotlin/theinvisiblehand/dispatch/LootDispatchTargetSelectionFormatter.kt`

This makes it awkward to:
- swap faction voices
- iterate with Gemini output
- review text in bulk
- keep scenario coverage complete
- add first-time/repeat variants later

The project already uses `org.json.JSONObject` for config loading in `TIHConfig.kt`, so the storytelling system should fit that style rather than introducing a heavyweight serialization dependency.

## Questions and Answers
- Q: Should the storytelling text live in Kotlin code or external data?
  - A: External JSON, with Kotlin wrappers and validation.
- Q: Should the runtime select from a single flat table or a structured pack?
  - A: A structured pack by faction and scenario key.
- Q: Should generated text be stored as one giant document or per-feature resource?
  - A: One feature-specific JSON pack under `data/config/` to keep iteration simple.
- Q: Should the mod depend on kotlinx serialization or Jackson for this?
  - A: No. Reuse `org.json` and manual parsing because it already matches the project.

## Design
### Recommended approach
Use one external JSON file:
- `data/config/tih_loot_dispatch_dialogue.json`

Load it into Kotlin wrappers that expose typed accessors.

### JSON shape
```json
{
  "version": 1,
  "defaultFaction": "independent",
  "scenarioKeys": [
    "first_time_greeting",
    "repeat_greeting",
    "menu_prompt",
    "target_market_prompt",
    "target_market_selected",
    "target_market_invalid",
    "no_valid_market_targets",
    "commodity_picker_intro",
    "commodity_selected",
    "commodity_empty",
    "commodity_changed_profit_update",
    "best_route_requires_selection",
    "best_route_selected",
    "estimated_profit",
    "dispatch_missing_target",
    "dispatch_missing_selection",
    "transfer_success",
    "transfer_failed",
    "dispatch_launched",
    "dismiss",
    "launch_notification_title",
    "launch_notification_destination_line",
    "sale_notification_title",
    "sale_notification_market_line",
    "sale_notification_goods_line",
    "sale_notification_credits_line"
  ],
  "factions": {
    "tritachyon": {
      "voiceNotes": ["optional comments for writers"],
      "lines": {
        "first_time_greeting": ["...", "...", "..."],
        "repeat_greeting": ["...", "...", "..."],
        "menu_prompt": ["...", "...", "..."]
      }
    },
    "independent": {
      "voiceNotes": [],
      "lines": {}
    },
    "pirates": {
      "voiceNotes": [],
      "lines": {}
    }
  }
}
```

### Kotlin model
```kotlin
internal enum class LootDispatchDialogueFaction {
    TRITACHYON,
    INDEPENDENT,
    PIRATES
}

internal enum class LootDispatchDialogueKey {
    FIRST_TIME_GREETING,
    REPEAT_GREETING,
    MENU_PROMPT,
    TARGET_MARKET_PROMPT,
    TARGET_MARKET_SELECTED,
    TARGET_MARKET_INVALID,
    NO_VALID_MARKET_TARGETS,
    COMMODITY_PICKER_INTRO,
    COMMODITY_SELECTED,
    COMMODITY_EMPTY,
    COMMODITY_CHANGED_PROFIT_UPDATE,
    BEST_ROUTE_REQUIRES_SELECTION,
    BEST_ROUTE_SELECTED,
    ESTIMATED_PROFIT,
    DISPATCH_MISSING_TARGET,
    DISPATCH_MISSING_SELECTION,
    TRANSFER_SUCCESS,
    TRANSFER_FAILED,
    DISPATCH_LAUNCHED,
    DISMISS,
    LAUNCH_NOTIFICATION_TITLE,
    LAUNCH_NOTIFICATION_DESTINATION_LINE,
    SALE_NOTIFICATION_TITLE,
    SALE_NOTIFICATION_MARKET_LINE,
    SALE_NOTIFICATION_GOODS_LINE,
    SALE_NOTIFICATION_CREDITS_LINE,
}

internal data class LootDispatchDialogueEntry(
    val variants: List<String>
)

internal data class LootDispatchFactionDialoguePack(
    val faction: LootDispatchDialogueFaction,
    val voiceNotes: List<String>,
    val lines: Map<LootDispatchDialogueKey, LootDispatchDialogueEntry>
)

internal data class LootDispatchDialoguePack(
    val version: Int,
    val defaultFaction: LootDispatchDialogueFaction,
    val factions: Map<LootDispatchDialogueFaction, LootDispatchFactionDialoguePack>
)
```

### Runtime service
```kotlin
internal object LootDispatchDialogueRegistry {
    fun load()
    fun getLine(
        faction: LootDispatchDialogueFaction,
        key: LootDispatchDialogueKey,
        seedHint: String? = null
    ): String
}
```

### Formatting strategy
Keep placeholder interpolation in Kotlin, not in raw JSON parsing.

Recommended helper:
```kotlin
internal object LootDispatchDialogueFormatter {
    fun format(template: String, values: Map<String, String>): String
}
```

Templates may contain placeholders such as:
- `{marketName}`
- `{selectedUnits}`
- `{selectedStacks}`
- `{profit}`
- `{soldUnits}`
- `{soldGoods}`
- `{creditsReturned}`
- `{reason}`

## Implementation plan
1. Add pure enums/data classes for dialogue pack types.
2. Add parser/validator using `JSONObject` and `JSONArray`.
3. Add registry with fallback to default faction and finally fallback hardcoded English line if resource loading fails.
4. Refactor current hardcoded formatters to request templates by key, then inject placeholders.
5. Add tests for:
   - JSON parsing
   - missing key fallback
   - placeholder replacement
   - unknown faction fallback
   - empty variant rejection
6. Add the generated text pack JSON under `data/config/`.

## Validation rules
- `version` is required and must currently equal `1`.
- `defaultFaction` is required and must be one of `tritachyon`, `independent`, `pirates`.
- Every faction block must contain `lines`.
- Each known key must map to a non-empty array of non-blank strings.
- `voiceNotes` is optional and ignored at runtime.
- Unknown keys should log a warning, not fail the load.
- Missing keys should fall back to the default faction.
- If default faction is also missing the key, use a final hardcoded safe fallback in Kotlin.

## Examples
### Good
```json
"estimated_profit": [
  "Liquidation of these assets is projected to yield {profit}.",
  "Current market models suggest a return of {profit}.",
  "Expected yield from this dispatch is {profit}."
]
```

### Bad
```json
"estimated_profit": "Expected yield is {profit}."
```
Reason: must be an array so the runtime can vary lines.

### Good
```json
"commodity_selected": [
  "We locked in {selectedUnits} units across {selectedStacks} stacks.",
  "Manifest updated: {selectedUnits} units in {selectedStacks} stacks.",
  "Cargo allocation confirmed for {selectedUnits} units over {selectedStacks} stacks."
]
```

### Bad
```json
"commodity_selected": []
```
Reason: empty arrays should be rejected during validation.

## Trade-offs
### Option A — recommended: external JSON + Kotlin wrappers
Pros:
- easiest for Gemini output
- easiest for writers to review
- matches existing `org.json` project style
- no new dependency
- can be validated at load time

Cons:
- manual parser code
- schema drift must be checked by tests

### Option B — hardcoded Kotlin maps
Pros:
- strongly typed from the start
- simplest runtime loading

Cons:
- bad for writer workflow
- awkward for Gemini output
- noisy diffs

### Option C — one JSON file per faction
Pros:
- easy ownership split by faction

Cons:
- more file churn
- more loader complexity
- harder to verify complete scenario coverage at a glance

## Recommendation
Choose Option A:
- one JSON file for the whole loot dispatch storytelling pack
- Kotlin enums/data wrappers for safety
- `org.json` parser matching `TIHConfig.kt`
- runtime fallback layers so bad content cannot break the feature

## Implementation note
This design intentionally separates:
- content selection
- placeholder formatting
- faction selection
- UI rendering

That keeps the current loot-dispatch state machine intact while allowing the text to become fully data-driven.
