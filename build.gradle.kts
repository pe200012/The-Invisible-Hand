import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    kotlin("jvm") version "2.3.21"
}

evaluationDependsOn(":core")

val modVersion = providers.gradleProperty("mod.version").get()

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // LazyLib ships the Kotlin 2.1 runtime the game loads; never call newer stdlib API.
        apiVersion.set(KotlinVersion.KOTLIN_2_1)
        languageVersion.set(KotlinVersion.KOTLIN_2_1)
        moduleName.set("TheInvisibleHand")
    }
}

// ---------------------------------------------------------------------------
// Game and dependency jars (compileOnly: the game provides them at runtime)
// ---------------------------------------------------------------------------

fun pathProperty(name: String) = file(providers.gradleProperty(name).get())

val starsectorCoreDir = pathProperty("starsector.coreDir")
val lazylibDir = pathProperty("starsector.lazylibDir")
val lunalibSource = pathProperty("starsector.lunalib")

val extractLunaLibJar by tasks.registering(Copy::class) {
    description = "Extracts LunaLib.jar when starsector.lunalib points at the release zip."
    onlyIf { lunalibSource.name.endsWith(".zip") }
    from(zipTree(lunalibSource)) {
        include("**/jars/LunaLib.jar")
        eachFile { path = name }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("tmp/lunalib"))
}

val lunalibJar: File =
    if (lunalibSource.name.endsWith(".zip")) layout.buildDirectory.file("tmp/lunalib/LunaLib.jar").get().asFile
    else lunalibSource

val gameJars = files(
    starsectorCoreDir.resolve("starfarer.api.jar"),
    starsectorCoreDir.resolve("starfarer_obf.jar"),
    starsectorCoreDir.resolve("xstream-1.4.10.jar"),
    starsectorCoreDir.resolve("json.jar"),
    starsectorCoreDir.resolve("log4j-1.2.9.jar"),
    starsectorCoreDir.resolve("lwjgl.jar"),
    starsectorCoreDir.resolve("lwjgl_util.jar"),
    pathProperty("starsector.nexerelinJar"),
    lazylibDir.resolve("LazyLib.jar"),
    lazylibDir.resolve("LazyLib-Kotlin.jar"),
    lunalibJar,
)

dependencies {
    implementation(project(":core"))
    compileOnly(gameJars)
    compileOnly(files(pathProperty("starsector.ltvJar")))

    testImplementation(gameJars)
    testImplementation(testFixtures(project(":core")))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// EconomyEngine implements this 0.98.5a listener. The default 0.98a API lacks its declaration.
val compileLtvApi by tasks.registering(JavaCompile::class) {
    source("src/ltvApi")
    classpath = files(starsectorCoreDir.resolve("starfarer.api.jar"))
    destinationDirectory.set(layout.buildDirectory.dir("ltvApi"))
    options.release.set(17)
}

dependencies {
    compileOnly(files(compileLtvApi))
}

// Bribes and commodity availability use newer signatures on existing classes. Keep those partial
// declarations off the Kotlin and runtime classpaths and out of the mod jar.
val compileExtendedApi by tasks.registering(JavaCompile::class) {
    source("src/extendedApi")
    classpath = files(starsectorCoreDir.resolve("starfarer.api.jar"))
    destinationDirectory.set(layout.buildDirectory.dir("extendedApi"))
    options.release.set(17)
}

tasks.compileJava {
    classpath = files(compileExtendedApi) + classpath
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(extractLunaLibJar)
}

tasks.test {
    useJUnitPlatform()
    val modJar = tasks.jar.flatMap { it.archiveFile }
    inputs.file(modJar)
    systemProperty("tih.modJar", modJar.get().asFile.absolutePath)
    systemProperty("tih.repoRoot", projectDir.absolutePath)
    // The game launches with these so XStream 1.4.10 can read collections on Java 17.
    jvmArgs(
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens=java.base/java.text=ALL-UNNAMED",
        "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
    )
}

// ---------------------------------------------------------------------------
// Mod jar: the classes of this project and :core, no third-party code
// ---------------------------------------------------------------------------

val coreMainOutput = project(":core").extensions.getByType<SourceSetContainer>()["main"].output

tasks.jar {
    archiveFileName.set("TheInvisibleHand.jar")
    destinationDirectory.set(file("jars"))
    from(coreMainOutput)
    duplicatesStrategy = DuplicatesStrategy.FAIL
}

// ---------------------------------------------------------------------------
// Release metadata must agree with mod.version
// ---------------------------------------------------------------------------

val verifyModMetadata by tasks.registering {
    group = "verification"
    description = "Fails when mod_info.json, the .version file or CHANGELOG.md disagree with mod.version."
    val modInfo = file("mod_info.json")
    val versionFile = file("the_invisible_hand.version")
    val changelog = file("CHANGELOG.md")
    inputs.files(modInfo, versionFile, changelog)
    inputs.property("modVersion", modVersion)
    doLast {
        val (major, minor, patch) = modVersion.split('.')
        fun versionObject(text: String, source: String): String {
            fun field(name: String) = Regex("\"$name\"\\s*:\\s*\"?([0-9]+)\"?").find(text)?.groupValues?.get(1)
                ?: throw GradleException("$source has no \"$name\" version field")
            return "${field("major")}.${field("minor")}.${field("patch")}"
        }
        val problems = buildList {
            val modInfoVersion = versionObject(modInfo.readText(), modInfo.name)
            if (modInfoVersion != modVersion) add("${modInfo.name} has $modInfoVersion")
            val versionFileVersion = versionObject(versionFile.readText(), versionFile.name)
            if (versionFileVersion != modVersion) add("${versionFile.name} has $versionFileVersion")
            val changelogTop = Regex("(?m)^## v([0-9.]+)").find(changelog.readText())?.groupValues?.get(1)
            if (changelogTop != modVersion) add("${changelog.name} starts with v$changelogTop")
        }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "mod.version in gradle.properties is $major.$minor.$patch but " + problems.joinToString("; ") +
                    ". Set them to the same version; the top CHANGELOG.md heading is \"## v$modVersion\".",
            )
        }
    }
}

tasks.check {
    dependsOn(verifyModMetadata)
}

// ---------------------------------------------------------------------------
// Release archives: English, and Chinese with localization/zh_CN overlaid
// ---------------------------------------------------------------------------

fun Zip.modContent(overlay: String?) {
    dependsOn(tasks.jar, verifyModMetadata)
    destinationDirectory.set(file("dist"))
    // With EXCLUDE the first copy of a path wins, so the overlay is added first.
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    into("TheInvisibleHand") {
        if (overlay != null) from(overlay)
        from("mod_info.json", "the_invisible_hand.version", "CHANGELOG.md")
        from("jars") { into("jars"); include("TheInvisibleHand.jar") }
        from("data") { into("data") }
        from("graphics") { into("graphics"); exclude("**/*~") }
    }
}

val packageModEnglish by tasks.registering(Zip::class) {
    group = "distribution"
    archiveFileName.set("TheInvisibleHand-$modVersion.zip")
    modContent(overlay = null)
}

val packageModChinese by tasks.registering(Zip::class) {
    group = "distribution"
    archiveFileName.set("TheInvisibleHand-$modVersion-zh_CN.zip")
    modContent(overlay = "localization/zh_CN")
}

tasks.register("packageMod") {
    group = "distribution"
    description = "Builds the English and Chinese release archives in dist/."
    dependsOn(packageModEnglish, packageModChinese)
}
