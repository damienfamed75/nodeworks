plugins {
    id("net.neoforged.moddev")
}

// Use NeoForm for vanilla MC deobfuscation, no Loom, no lock conflicts
neoForge {
    neoFormVersion = providers.gradleProperty("neoform_version").get()

    // Apply the neoforge-module access transformer at common's compile time so
    // common code can reach private Mojang APIs that NeoForge opens at runtime.
    // Without this the Kotlin compiler refuses the references even though they
    // resolve fine in-game.
    accessTransformers.from(rootProject.file("neoforge/src/main/resources/META-INF/accesstransformer.cfg"))

    // Minecraft classes on the unit-test classpath too, so tests can call parsers that
    // take vanilla types (FilterRule.parse) without a running game.
    addModdingDependenciesTo(sourceSets.test.get())
}

repositories {
    maven {
        name = "Jared"
        url = uri("https://maven.blamejared.com/")
    }
    maven {
        name = "Modrinth"
        url = uri("https://api.modrinth.com/maven")
        content { includeGroup("maven.modrinth") }
    }
}

dependencies {
    compileOnly("org.spongepowered:mixin:0.8.7")

    // Lua scripting engine (platform-agnostic)
    implementation("org.luaj:luaj-jse:3.0")

    // JEI API (compile-only, optional integration)
    compileOnly("mezz.jei:jei-${providers.gradleProperty("minecraft_version").get()}-common-api:${providers.gradleProperty("jei_version").get()}")

    // Item Borders, optional. Only its loader-neutral ItemBorders class is referenced, see
    // damien.nodeworks.compat.ItemBordersCompat.
    compileOnly("maven.modrinth:item-borders:${providers.gradleProperty("itemborders_version").get()}")

    // JUnit 5 for pure-logic unit tests. Tests that don't need a Minecraft world
    // (parsers, registries, algorithms like the polling round-robin) live in
    // src/test/kotlin and run via `./gradlew test`. Tests that need a real
    // server should be migrated to NeoForge GameTests later.
    val junitVersion = providers.gradleProperty("junit_version").get()
    testImplementation("org.junit.jupiter:junit-jupiter-api:$junitVersion")
    testImplementation("org.junit.jupiter:junit-jupiter-params:$junitVersion")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:$junitVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.named<Test>("test") {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}
