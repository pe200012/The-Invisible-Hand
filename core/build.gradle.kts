import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    kotlin("jvm")
    `java-test-fixtures`
}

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
        moduleName.set("TheInvisibleHand-core")
    }
}

dependencies {
    // The XStream version the game ships; save-compatibility checks must read XML the way the game does.
    testFixturesApi("com.thoughtworks.xstream:xstream:1.4.10")
    testFixturesImplementation(kotlin("reflect"))

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.json:json:20240303")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // Data-file and lint tests read these from the repository root; declared so edits there rerun them.
    systemProperty("tih.repoRoot", rootProject.projectDir.absolutePath)
    for (path in listOf("data", "localization", "graphics", "src/main/kotlin")) {
        inputs.dir(rootProject.file(path)).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("repo-$path")
    }
    inputs.file(rootProject.file("mod_info.json")).withPathSensitivity(PathSensitivity.RELATIVE)
    // The game launches with these so XStream 1.4.10 can read collections on Java 17.
    jvmArgs(
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens=java.base/java.text=ALL-UNNAMED",
        "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
    )
}
