# The Invisible Hand

A Starsector mod that adds two features:

- **Auto-trade** for Nexerelin special task groups. The group buys commodities where they are in excess, several at a time, and sells them where they are short; profits and losses settle with your monthly income.
- **Loot Dispatch**, an ability that packs the loot the player chooses into a beacon. A hired courier or one of the player's task groups collects it, then sells it at a market or takes it to one of the player's storages.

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

