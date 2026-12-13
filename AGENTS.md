- CI builds only `:core`. Run `./gradlew build`, which also compiles the game layer against the jars
  `gradle.properties` points to, before you call a change done.
- `master` is what Version Checker reads: pushing it tells every player to update. Work on a branch and
  move `master` only once the release download is live.
