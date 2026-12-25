# The Invisible Hand

A Starsector mod that gives Nexerelin special task groups work to do:

- **Auto-trade**. The group buys from the same stock you see at the market, including optional per-fleet black market trading for contraband. Purchases are paid from your credits and returned on sale, while profits settle with your monthly income. Groups reserve goods while en route, coordinate budgets and market stock, and integrate directly with LTV-Economy when enabled.
- **Logistics**. The group buys ships, weapons, fighters, hullmods, items and commodities at markets across the sector (with port-intel snapshots and finite wishlists in Extended Mode, or whenever enabled in settings), and moves what your storages hold: to another storage, to you, into a colony's resource stockpile, or to a market for sale, once or on a schedule. You can also hand cargo directly to a nearby task group to sell or store.
- **Loot Dispatch**. The ability seals the loot you choose into a cache on an uncolonized planet or asteroid. A hired courier or one of your task groups collects it, then sells it at a market or takes it to one of your storages.

The mod targets Starsector 0.98.5a (including Extended Mode) and remains compatible with 0.98a. It requires Nexerelin and LazyLib; LunaLib and LTV-Economy are optional. Forum thread: <https://fractalsoftworks.com/forum/index.php?topic=34932>.

## Building

The mod compiles against jars that cannot be redistributed: the game itself, Nexerelin, LazyLib, LunaLib and LTV-Economy. `gradle.properties` says where to find them. The defaults point at folders in the repository root that git ignores. To use a game install instead, override the paths in `~/.gradle/gradle.properties`:

```properties
starsector.coreDir=/path/to/Starsector
starsector.nexerelinJar=/path/to/Starsector/mods/Nexerelin/jars/ExerelinCore.jar
starsector.lazylibDir=/path/to/Starsector/mods/LazyLib/jars
starsector.lunalib=/path/to/Starsector/mods/LunaLib/jars/LunaLib.jar
starsector.ltvJar=/path/to/Starsector/mods/LTV_Economy/jars/main/ltv_economy.jar
```

| Command | Result |
|---|---|
| `./gradlew build` | Compiles, runs all tests, checks release metadata, writes `jars/TheInvisibleHand.jar` |
| `./gradlew :core:check` | Tests only the game-independent code and data files; needs no game jars (this is what CI runs) |
| `./gradlew packageMod` | Writes `dist/TheInvisibleHand-<version>.zip` and `dist/TheInvisibleHand-<version>-zh_CN.zip` |

To play a development build, link or copy the repository folder into `Starsector/mods/`: `mod_info.json` already points at `jars/TheInvisibleHand.jar`.

