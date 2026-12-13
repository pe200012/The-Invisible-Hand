# The Invisible Hand

A Starsector mod that adds two features:

- **Auto-trade** for Nexerelin special task groups. The group buys commodities where they are in excess and sells them where they are short, and the profit goes to the player.
- **Loot Dispatch**, an ability that calls a freighter group to sell loot the player chooses.

The mod requires Starsector 0.98a, Nexerelin and LazyLib; LunaLib is optional. Forum thread: <https://fractalsoftworks.com/forum/index.php?topic=34932>.

## Building

The mod compiles against jars that cannot be redistributed: the game itself, Nexerelin, LazyLib and LunaLib. `gradle.properties` says where to find them. The defaults point at folders in the repository root that git ignores. To use a game install instead, override the paths in `~/.gradle/gradle.properties`:

```properties
starsector.coreDir=/path/to/Starsector
starsector.nexerelinJar=/path/to/Starsector/mods/Nexerelin/jars/ExerelinCore.jar
starsector.lazylibDir=/path/to/Starsector/mods/LazyLib/jars
starsector.lunalib=/path/to/Starsector/mods/LunaLib/jars/LunaLib.jar
```

| Command | Result |
|---|---|
| `./gradlew build` | Compiles, runs all tests, checks release metadata, writes `jars/TheInvisibleHand.jar` |
| `./gradlew :core:check` | Tests only the game-independent code and data files; needs no game jars (this is what CI runs) |
| `./gradlew packageMod` | Writes `dist/TheInvisibleHand-<version>.zip` and `dist/TheInvisibleHand-<version>-zh_CN.zip` |

To play a development build, link or copy the repository folder into `Starsector/mods/`: `mod_info.json` already points at `jars/TheInvisibleHand.jar`.

To release, change `mod.version` in `gradle.properties`, then update `mod_info.json`, `the_invisible_hand.version` and the top entry of `CHANGELOG.md` to match. The build fails until all four agree.

## Layout

| Path | Content |
|---|---|
| `core/` | Pure Kotlin with no game dependency: settings model, route search, trade planner, budget sharing, the auto-trade state machine, loot dispatch rules. Unit and simulation tests live in `core/src/test`. |
| `src/main/kotlin/theinvisiblehand/` | The game layer: adapters that implement the `core` ports with the Starsector API, the sector scripts, the intel entry, the dialogs, rule commands and v1 save migration. |
| `data/` | Game data: `config/tih_config.json` (all settings with their defaults), `strings/strings.json` (all player-facing text), `campaign/rules.csv`, `campaign/abilities.csv`. |
| `localization/zh_CN/` | Chinese versions of the data files that contain text; packaging lays them over `data/`. |
| `docs/plans/` | Design notes. `2026-12-13-v2-rewrite-design.md` describes the current architecture. |

## Rules for changes

- **Settings**: declare a setting only in `core/.../settings/SettingDefs.kt`, then add its default to `tih_config.json` and its `name`/`desc` strings in both string tables. `DataFilesTest` fails if any of them is missing.
- **Text**: player-facing text goes into `data/strings/strings.json` with an entry in the Chinese table. Use `%1$s`-style placeholders and never a bare `%`.
- **Save compatibility**: classes written into save files keep their fully qualified names forever. They are listed in `SaveCompatibilityTest`. The game skips XML fields it does not know but fails on classes it cannot find. New fields in persisted classes need a value in `readResolve()`, because XStream bypasses constructors.
